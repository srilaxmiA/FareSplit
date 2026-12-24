# FareSplit: is your multi-city ticket overpriced?

You describe a trip in one sentence. A team of agents prices it three ways and tells you the cheapest way to buy it:

1. as **one multi-city ticket**,
2. as **separate one-way tickets**,
3. from **each country on the route** (its local point of sale and currency), including a mix where every leg is bought from whichever country sells it cheapest.

Optionally it also prices the cities in reverse order.

You choose the cabin (economy, premium economy or business) and a stops limit (direct only, up to 1 stop, up to 2 stops, or any). Both are set on the page or in the API call (`cabin`, `maxStops`), not read from the sentence, and every search in the run uses them.

Built for the Daytona HackSprint Singapore with **Spring AI 2.1** (Java 21, Spring Boot 4.1), **Daytona** sandboxes, **Qwen** (or any OpenAI-compatible model, e.g. one hosted on **Nosana**) and the SerpApi Google Flights API.

![Sample run](docs/screenshot-sample-run.png)

The screenshot is a run on sample data with a scripted test model.

## Why not a VPN

Fares differ by point of sale, but a VPN is the wrong tool: prices usually follow the site's country version and billing country, not your IP, and scraping airline sites through a VPN breaks their terms. FareSplit asks a flight API for each country's price instead (`gl` and `currency` parameters).

## How the agents work

```
            traveller's sentence
                    │
            ┌───────▼────────┐   validator (code) rejects unknown airports / bad dates,
            │  Intake agent  │◄─ sends the exact problems back, max 3 attempts
            └───────┬────────┘
                    │ TripRequest (structured)
            ┌───────▼────────┐
            │  Orchestrator  │   plain code: builds routes R1/R2, picks markets, sets budgets
            └─┬─────┬──────┬─┘
     parallel │     │      │      one sub-agent per country, each with a FRESH context
        ┌─────▼─┐ ┌─▼────┐ ┌▼─────┐ and its OWN Daytona sandbox
        │SG desk│ │JP desk│ │KR desk│  tools: priceMultiCity, priceOneWay
        └─────┬─┘ └─┬────┘ └┬─────┘  answer: quote ids only
              │     │       │
            ┌─▼─────▼───────▼─┐
            │   Quote ledger  │   every price in the app comes from here
            └───────┬─────────┘
            ┌───────▼────────┐
            │ Fare calculator│   code: currency conversion, card fee, totals, ranking
            └───────┬────────┘
                    │ fact sheet (a few lines)
            ┌───────▼────────┐   grounding check (code): every number must be on the fact sheet;
            │ Advisor agent  │◄─ one retry, then a code-written summary
            └────────────────┘
```

| Pattern | Where |
|---|---|
| Orchestrator-workers, parallel sub-agents | `Orchestrator.java`, `MarketDeskAgent.java` |
| Evaluator-optimizer (check, feed back, retry) | `IntakeAgent.java`, `AdvisorAgent.java` |
| Skills with progressive disclosure | `resources/skills/*/SKILL.md`, `SkillRegistry.java`, `SkillTools.java` |
| One guarded loop for every agent | `agent/AgentLoop.java` |

### Less hallucination

- **Agents never write prices.** A desk answers with quote ids such as `JP-R1-L2-1`. Code checks each id against the ledger and replaces anything invalid.
- **Agents cannot invent inputs.** Desk tools take a route id and a leg number, not airports or dates. Intake can only use airport codes returned by its lookup tool, and code validates them again.
- **No model arithmetic.** Currency conversion, card fees, totals and savings are computed in `FareCalculator` and `FxService`.
- **Grounding check on free text.** `GroundingGuard` rejects any number in the advisor's text that is not on its fact sheet.
- **Deterministic fallback.** If an agent fails, loops or answers badly, code fills the gap from the ledger, and the UI shows that it did.

### Context control and context rot

- **Isolation:** each sub-agent starts with a fresh context holding only its own task. Agents exchange small records, never transcripts. The advisor sees a fact sheet of a few lines.
- **Skills on demand:** the advisor's system prompt carries one line per skill; the full instructions load only when it calls `loadSkill`. A desk has a single skill it always needs, so code puts it in the desk's prompt and saves a model turn.
- **Small tool results:** at most four options per search, one short line each (quote id, price, duration, stops). Airlines, times and raw data stay in the ledger.
- **Compaction:** only the newest tool results stay in the prompt in full; older ones shrink to a stub.
- **No shared chat memory.** A retry runs in a new context with only the feedback added.

### Loop controls (`AgentLoop`)

Per agent: maximum LLM turns, maximum tool calls, token budget and wall-clock timeout. A repeated identical tool call gets the cached result; a third repeat ends the loop. When any limit is hit, the agent gets one final turn with no tools. Per run: a hard cap on flight searches and a run timeout. All limits are in `application.properties`.

### Scaling

- Desks run in parallel on virtual threads, one sandbox each, so run time stays close to the slowest desk as you add countries.
- `faresplit.max-parallel-desks` caps sandboxes in use across all concurrent runs.
- Identical searches inside a run are served from cache.
- Live search results are also reused between runs for `faresplit.search-cache-ttl` (6 hours by default), so repeating a trip costs no flight-API calls. The activity log says when prices were reused and how old they are.
- Apart from that search cache (files in `.faresplit-cache/`), the orchestrator keeps no state between runs, so the app can run as several instances behind a load balancer.
- Token cost per agent stays flat as the trip grows, because contexts are isolated and compacted.

## Setup

Needs Java 21+. With `FARESPLIT_EXECUTOR=local` it also needs `python3`.

```bash
cp .env.example .env
```

Fill in `.env`, then run the offline tests (no keys needed; they use a scripted model and sample fares):

```bash
./mvnw test
```

Check your keys:

```bash
./mvnw spring-boot:run -Dspring-boot.run.profiles=check
```

Run:

```bash
./mvnw spring-boot:run
```

Open http://localhost:8080.

**No keys yet?** Set `FARESPLIT_EXECUTOR=local` and leave `SERPAPI_KEY` blank. You still need an LLM key. The app then runs on sample fares and says so on the page.

## Known limits

- **Not yet run against live services.** The pipeline is verified with a scripted model and sample fares. Daytona, Qwen and SerpApi calls are written against their SDKs and docs but have not been exercised with real keys.
- **SerpApi details to confirm on first live run:** that `gl` changes prices, and that the price on a multi-city result is the total for the whole trip. The app treats it as the total.
- **Quota:** one run uses up to 24 searches (3 countries × 2 orders × 4 searches). SerpApi's free tier is reported as about 250 a month. Lower `faresplit.max-markets` or keep the city order fixed to use 12. A trip that was already priced in the last 6 hours uses none; set `FARESPLIT_SEARCH_CACHE_TTL=0` to always fetch fresh prices.
- **Daytona network:** on Daytona's lower tiers sandboxes have restricted internet access, so the flight API call from inside a sandbox may be blocked. If so, set `FARESPLIT_FETCH=host`: the app fetches the flight and exchange-rate data and each desk's sandbox still parses it. (Or set `FARESPLIT_EXECUTOR=local`, or ask Daytona for a tier with open network access.)
- **Sample fares are generated**, so the savings they show mean nothing.
- Point-of-sale differences in Google Flights data may be small. Airline sites can differ more, and some refuse foreign cards.
- 56 major airports are supported (`resources/airports.csv`); add rows for more.

## Troubleshooting

- `DAYTONA_API_KEY is not set`: fill in `.env`, or set `FARESPLIT_EXECUTOR=local`.
- "Could not understand the trip": name major cities, a start date and nights per city.
- A desk shows "code had to fill gaps": the model looped or answered badly; results are still complete. Try `qwen-max`.
- LLM `401`/`404`: base URL, key and model name must come from the same provider.

## Evals

A set of test trips is run through the real agents and scored by code. With `FARESPLIT_EXECUTOR=daytona`, every country desk in every case runs its skill scripts in its own Daytona sandbox, and cases run in parallel.

```bash
./mvnw spring-boot:run -Dspring-boot.run.profiles=eval
```

- **Cases** are in `src/main/resources/evals/cases.json`: 3 full-pipeline trips, 3 intake-only requests, and 2 bad requests that must be rejected (unknown cities, a past date). Dates use `{+N}` (days from today), so cases never go stale.
- **Fares are sample data** in eval mode, so runs are repeatable and use no SerpApi quota. Only the LLM is under test.
- **Invariants** must be 100%: every quote ID exists in the ledger, options are sorted, the search budget and loop limits hold, the advice is grounded. If one breaks, the command exits with code 1.
- **Model quality** is scored separately: did intake understand the trip, did it reject bad requests, did each desk finish without hitting a limit, were its picks within 5% of the cheapest shown, was the advisor grounded on the first attempt. Token and time cost per run are reported too.
- **Reports** are written to `eval-reports/eval-<model>-<time>.json`.

To compare models, rerun with a different `LLM_MODEL` (and `LLM_BASE_URL`), for example Qwen Cloud against a model hosted on Nosana, and compare the two scorecards.

Settings: `faresplit.eval.parallel-cases` (default 2) sets how many cases run at once. With 3 desks per case, that is up to 6 sandboxes in use.

## Two models: Qwen and Nosana

By default every agent uses the main LLM (Qwen). To run the country desks on a Nosana-hosted model while intake and the advisor stay on Qwen, fill in these in `.env`:

```
NOSANA_BASE_URL=https://inference.nosana.com/v1
NOSANA_API_KEY=nos_xxxxxxxx
NOSANA_MODEL=<model name from your Nosana dashboard>
```

- The desks are the right place for it: there are several, they run in parallel, and they make most of the LLM calls.
- The model must support tool calling. If it does not, each desk ends with `ERROR` and code fills in the cheapest fares, so you still get a result, but the desks did no real work.
- The results page shows which model each group of agents used. The `check` profile tests the desk model too.
- Leave `NOSANA_API_KEY` or `NOSANA_MODEL` blank to go back to one model.

## Alook

See [docs/alook.md](docs/alook.md): how to start Alook, three agent roles for this project, and a plain JSON endpoint (`POST /api/plan/sync`) that an agent can call.

## Run it in Daytona

There are two levels.

**1. Desks in Daytona (default).** Run the app on your laptop with `FARESPLIT_EXECUTOR=daytona`. Each country desk gets its own sandbox, deleted when the run ends. This is the setup to demo.

**2. The whole web app in a Daytona sandbox**, with a public link:

```bash
./mvnw -q -DskipTests package
```

```bash
pip install "daytona>=2,<3"
```

```bash
python scripts/deploy_to_daytona.py
```

The script creates a sandbox, installs Java if needed, uploads the jar, starts the app and prints a link valid for 6 hours. The app inside still creates one sandbox per desk. Your keys from `.env` are passed into the sandbox, so use only your own account, and delete the sandbox afterwards.

This script has not been run against real Daytona. The likely problems are network limits on lower Daytona tiers (the app must reach your LLM and the Daytona API from inside the sandbox) and Java not installing on the default image.

## Upload a ticket image

Already booked? Upload a PNG, JPEG or WebP of a ticket, booking confirmation or itinerary and click **Read ticket**.

1. A vision model (`VISION_MODEL`, default `qwen3-vl-plus` on your main LLM endpoint and key) copies the flights, dates, passengers and total price from the image.
2. Code checks it: every airport must be a supported one, flights must connect, dates must be in order. A bad reading goes back to the model once with the exact problems; after that the upload is rejected and you type the trip instead.
3. Code, not the model, works out the nights and writes the trip sentence. It fills the box and the "Price paid" fields for you to check and correct.
4. Run as usual. A "Your ticket compared" panel shows what you paid next to the cheapest option found now. The conversion and the difference are code.

Limits: one image, up to 8 MB, up to 4 flights, airports from `airports.csv`. Fares change daily, so this compares today's prices with what you paid then. If the ticket has no flight back to the origin, FareSplit still prices one and says so.

API: `POST /api/ticket` (multipart field `file`) returns `{request, paidAmount, paidCurrency, notes}`. `POST /api/plan` accepts optional `paidAmount` and `paidCurrency`.
