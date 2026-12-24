package dev.faresplit;

import static dev.faresplit.FakeLlm.call;
import static dev.faresplit.FakeLlm.say;
import static org.assertj.core.api.Assertions.assertThat;

import dev.faresplit.model.Models.AgentStats;
import dev.faresplit.model.Models.FareReport;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Whole pipeline, offline: scripted LLM, sample flight data, skills run with local python3.
 * The scripted model misbehaves on purpose so each guard has something to catch:
 *   intake  - first answer uses an airport code that does not exist
 *   SG desk - behaves
 *   JP desk - reports a quote id that was never returned
 *   KR desk - calls the same tool forever, then answers with prose and an invented price
 *   advisor - first answer contains a saving that is not on the fact sheet
 */
@SpringBootTest
class FareSplitEndToEndTest {

    static final String START = LocalDate.now().plusDays(60).toString();
    static FakeLlm llm;

    static String script(FakeLlm.Turn t) {
        if (t.system().contains("You convert a traveller's request")) {
            String origin = t.user().contains("was rejected") ? "SIN" : "XXX";
            return say("{\"origin\":\"" + origin + "\",\"stops\":[{\"airport\":\"NRT\",\"nights\":5},"
                    + "{\"airport\":\"ICN\",\"nights\":4}],\"startDate\":\"" + START + "\",\"adults\":1,\"allowReorder\":false}");
        }
        if (t.system().contains("fare desk")) {
            String mk = t.system().substring(t.system().indexOf("You are the ") + 12, t.system().indexOf(" fare desk"));
            if (mk.equals("KR")) {
                return t.lastUser().contains("Stop calling tools") ? say("I think it costs about 123456 won.")
                        : call("priceMultiCity", "{\"routeId\":\"R1\"}");
            }
            return switch (t.toolResults()) {
                case 0 -> call("priceMultiCity", "{\"routeId\":\"R1\"}");
                case 1, 2, 3 -> call("priceOneWay", "{\"routeId\":\"R1\",\"legNumber\":" + t.toolResults() + "}");
                default -> say("{\"picks\":[{\"routeId\":\"R1\",\"multiCityQuoteId\":\"" + mk + "-R1-MC-1\",\"oneWayQuoteIds\":[\""
                        + mk + "-R1-L1-1\",\"" + mk + "-R1-L2-" + (mk.equals("JP") ? 9 : 1) + "\",\"" + mk
                        + "-R1-L3-1\"]}]}");
            };
        }
        // advisor
        if (t.toolResults() == 0 && !t.user().contains("was rejected")) {
            return call("loadSkill", "{\"name\":\"ticketing-risks\"}");
        }
        Matcher m = Pattern.compile("O1 \\|.*?total SGD ([0-9.]+)").matcher(t.user());
        m.find();
        String total = t.user().contains("was rejected") ? m.group(1) : "999.99";
        return say("{\"recommendedOptionId\":\"O1\",\"headline\":\"Buy option O1.\",\"recommendation\":\"It costs SGD "
                + total + " in total.\",\"risks\":[\"Separate tickets are not protected.\"]}");
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) throws Exception {
        llm = new FakeLlm(FareSplitEndToEndTest::script);
        registry.add("spring.ai.openai.base-url", llm::baseUrl);
        registry.add("spring.ai.openai.api-key", () -> "test");
        registry.add("faresplit.executor", () -> "local");
        registry.add("faresplit.serpapi-key", () -> "");
        // Offline means offline: ignore a desk model (e.g. Nosana) or search cache set in the developer's .env.
        registry.add("faresplit.desk-llm.model", () -> "");
        registry.add("faresplit.search-cache-ttl", () -> "0");
    }

    @AfterAll
    static void stop() {
        llm.stop();
    }

    @Autowired
    Orchestrator orchestrator;

    @Test
    void guardsCatchEveryMisbehaviourAndTheReportIsStillComplete() {
        List<String> events = new CopyOnWriteArrayList<>();
        FareReport report = orchestrator.run("Singapore to Tokyo 5 nights, Seoul 4 nights, back to Singapore",
                (type, data) -> events.add(type + " " + data));

        // Intake: the invented airport was rejected by code and repaired on the second attempt.
        assertThat(report.trip().origin()).isEqualTo("SIN");
        assertThat(stats(report, "intake#1")).isNotNull();
        assertThat(stats(report, "intake#2")).isNotNull();

        // Desks: three sub-agents, each in its own context.
        assertThat(stats(report, "desk-SG").stopReason()).isEqualTo("COMPLETED");
        assertThat(stats(report, "desk-SG").usedFallback()).isFalse();
        assertThat(stats(report, "desk-JP").usedFallback()).as("invented quote id replaced").isTrue();
        assertThat(stats(report, "desk-KR").stopReason()).as("loop detected").isEqualTo("REPEATED_CALLS");
        assertThat(stats(report, "desk-KR").toolCalls()).as("the repeated call ran once").isEqualTo(1);
        assertThat(stats(report, "desk-KR").usedFallback()).isTrue();

        // The report is complete anyway, and every quote id it shows exists in the ledger format.
        assertThat(report.options()).isNotEmpty();
        assertThat(report.options()).anyMatch(o -> o.baseline());
        assertThat(report.options()).anyMatch(o -> o.strategy().contains("each leg from its cheapest country"));
        assertThat(report.options()).allSatisfy(o -> assertThat(o.quoteIds()).allMatch(id -> id.matches("(SG|JP|KR)-R1-(MC|L[123])-[1-4]")));
        assertThat(report.options()).isSortedAccordingTo((a, b) -> a.totalHome().compareTo(b.totalHome()));

        // Advisor: the invented 999.99 was rejected; the second answer is grounded.
        assertThat(report.advice().grounded()).isTrue();
        assertThat(report.advice().recommendation()).doesNotContain("999.99")
                .contains(report.options().get(0).totalHome().toPlainString());
        assertThat(events).anyMatch(e -> e.contains("rejected by grounding check"));

        // Budgets: 3 desks x 4 searches, nothing more, and under the cap.
        assertThat((int) report.usage().get("searchesUsed")).isEqualTo(12);
        assertThat(report.sampleData()).isTrue();

        // Context control: by the SG desk's last turn, its oldest tool results were compacted,
        // and no desk ever saw another desk's quotes.
        String lastSgTurn = llm.turns.stream().filter(t -> t.system().contains("the SG fare desk"))
                .reduce((a, b) -> b).orElseThrow().body();
        assertThat(lastSgTurn).contains("[older result compacted]").doesNotContain("JP-R1").doesNotContain("KR-R1");
        String advisorTurn = llm.turns.stream().filter(t -> t.system().contains("You advise")).findFirst().orElseThrow().body();
        assertThat(advisorTurn).doesNotContain("priceOneWay").doesNotContain("-R1-L1-");
    }

    private static AgentStats stats(FareReport report, String agent) {
        return report.agents().stream().filter(a -> a.agent().equals(agent)).findFirst().orElse(null);
    }
}
