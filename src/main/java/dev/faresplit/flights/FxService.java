package dev.faresplit.flights;

import dev.faresplit.FareSplitProperties;
import dev.faresplit.exec.ScriptRunner;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Currency conversion is code, never the model. Rates are fetched once per run by the fx skill script. */
@Service
public class FxService {

    public record Rates(String base, Map<String, BigDecimal> perBase, String source, BigDecimal feePercent) {

        /** Amount in the home currency, with the card fee added when paying in a foreign currency. */
        public BigDecimal toHome(BigDecimal amount, String currency) {
            if (currency.equals(base)) return amount.setScale(2, RoundingMode.HALF_UP);
            BigDecimal rate = perBase.get(currency);
            if (rate == null) throw new IllegalStateException("no FX rate for " + currency);
            BigDecimal withFee = BigDecimal.ONE.add(feePercent.movePointLeft(2));
            return amount.divide(rate, 6, RoundingMode.HALF_UP).multiply(withFee).setScale(2, RoundingMode.HALF_UP);
        }
    }

    private final FareSplitProperties props;
    private final JsonMapper json;

    public FxService(FareSplitProperties props, JsonMapper json) {
        this.props = props;
        this.json = json;
    }

    public Rates fetch(ScriptRunner runner, String base) {
        return fetch(runner, base, false);
    }

    public Rates fetch(ScriptRunner runner, String base, boolean forceSample) {
        List<String> args = new ArrayList<>(List.of("--base", base));
        if (props.sampleData() || forceSample) {
            args.add("--sample");
        } else if (props.fetchOnHost()) {
            byte[] response = HostFetch.get("https://open.er-api.com/v6/latest/" + base);
            args.addAll(List.of("--response-file", runner.putFile("fx-" + base + ".json", response)));
        }
        String raw = runner.run("fx_rates.py", args, Map.of());
        JsonNode node = json.readTree(raw.substring(Math.max(0, raw.indexOf('{'))));
        if (!node.path("error").isNull()) {
            throw new IllegalStateException("FX rates unavailable: " + node.path("error").asString());
        }
        Map<String, BigDecimal> rates = new HashMap<>();
        node.path("rates").properties().forEach(e -> rates.put(e.getKey(), new BigDecimal(e.getValue().asString())));
        return new Rates(base, rates, node.path("source").asString(), BigDecimal.valueOf(props.cardFxFeePercent()));
    }
}
