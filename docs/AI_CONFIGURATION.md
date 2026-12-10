# AI-assisted learning — owner configuration workflow

AI is optional and **off by default**. Nothing paid happens until the owner configures a provider key, the model and its prices on
the owner's own coordination server, sets a monthly cap, and turns AI on in the app. None of this has been done in this delivery.

## What the AI is used for

The phone's own intelligence decides when outside interpretation is worth asking for. It asks from **measured evidence**, not on a
timer:

| When | Reason (trigger) | Typical evidence sent |
|---|---|---|
| Evening plan | Situation unfamiliar or conflicting; a poor or repeatedly ineffective outcome; declining backup; demand clearly above plan; season change; low confidence | Night demand relative to usable energy, harvest relative to demand, meter headroom, reserve and its uncertainty, the evaluated alternatives |
| Morning | Battery still recovering after an outage and no recovery principle validated yet | Reserve, uncertainty, bank size |
| Midday | Measured solar clearly below the issued forecast on most recent days (equipment performance) | Forecast low against measured harvest, shortfall days |
| Evening | Replay shows the plan needlessly cautious on ≥ 30 % of recent nights, none unsafe (improvement opportunity) | Share of over-cautious nights, unsafe nights (0) |
| Any time | Knowledge in use drifting; equipment replaced and knowledge missing | Recent contradictions; which equipment changed |

Each reply may propose at most three **bounded principles** (schema `consult-2`):
- night demand margin and extra reserve;
- how much expected solar to count on;
- extra reserve while recovering;
- share of the bank's energy to plan with;
- meter allowance to keep in hand;
- when cost decides between safe options.

None of these can operate equipment, change a charging current or relax a limit.

Every proposal is then tested by the phone itself — replay of saved nights or issued forecasts against measured harvest — and
becomes usable only if that test passes. Measured nights then support or contradict it. Rejected and contradicted proposals are kept,
so the same mistake is not adopted twice. All of this is visible in Activity › Care › Learning.

## Quality first, with spending protection kept

- **No artificial call limit.** A consultation happens whenever one of the reasons above is present. The only rules are:
  - one consultation per reason per day;
  - the same evidence is answered once for all phones;
  - a cached answer is reused.
- **The owner's monthly cap is a hard ceiling** (`AI_CAP_MICRO_USD`), enforced by a durable ledger on the server:
  - each call is reserved before it is sent and settled with the provider's reported usage;
  - if real usage ever exceeds the reservation, spending suspends itself until the owner resumes it.
- **The allowance serves the important questions first.** Routine reasons (a familiar but uncertain night, a season change, an
  improvement opportunity, low confidence) stop at **three quarters** of the cap. The last quarter is kept for:
  - equipment changes and missing knowledge;
  - poor or repeatedly ineffective outcomes;
  - battery behaviour and solar shortfall;
  - drift;
  - recovery;
  - unfamiliar, conflicting or abnormal situations.

  A routine question refused this way is recorded on the phone with that reason.
- **A request already sent is paid for even if it is no longer used.** Authority and equipment are checked before a request is
  sent: a phone that is no longer the controller, or whose equipment changed, sends nothing and spends nothing. But a request already
  on its way to the provider cannot be recalled. If authority or equipment changes while it is being answered:
  - the provider may still charge for it;
  - the server reconciles that charge against the monthly cap exactly as for any other call;
  - the phone records the reply and its cost as "not used" and learns nothing from it.
- **AI unavailable or cap reached:** nothing changes. The local planner keeps its validated knowledge and its cautious defaults, and
  says so.

## Sizing the monthly cap

The server reserves, per consultation, a deliberately high ceiling:
- **input**: about 3 400 tokens (system text, schema and evidence, counted as bytes) plus 512 tokens of provider overhead;
- **output**: up to 900 tokens.

The real usage is usually lower and is what gets settled.

**Formula**, using the provider's *current* published prices (`AI_INPUT_USD_PER_MTOK`, `AI_OUTPUT_USD_PER_MTOK`, in US dollars per
million tokens):

```
cost per consultation (reserved) ≈ 3 900 × input price / 1 000 000 + 900 × output price / 1 000 000
monthly cap ≈ cost per consultation × expected consultations per month × 1.5 (headroom)
```

**Example with illustrative prices only:**
- Assume an input price of 1 USD and an output price of 4 USD per million tokens. Check the provider's price list before choosing a
  cap: prices change.
- One consultation then reserves about 0.0075 USD.
- **Typical month:** a few unfamiliar or changed situations a week, say 30 consultations, costs about 0.23 USD.
- **Worst case:** a reason on every possible occasion every day, roughly 14 a day (420 a month), costs about 3.15 USD.
- A cap of 5 USD (`AI_CAP_MICRO_USD=5000000`) therefore never makes the architecture skip a useful question. The earlier
  0.50 USD default would. The cap can be anything from 0 to 100 USD (the hard ceiling compiled into the server).

## Steps (owner)

1. On the coordination server host, set:
   - `AI_ENABLED=1`
   - `OPENAI_API_KEY=<the owner's key>` (kept only on the server; never sent to phones, never backed up)
   - `AI_MODEL=<model name>`
   - `AI_INPUT_USD_PER_MTOK=<current input price>`
   - `AI_OUTPUT_USD_PER_MTOK=<current output price>`
   - `AI_CAP_MICRO_USD=<monthly cap in micro-dollars>` (for example 5000000 for 5 USD)

   The server refuses to start AI if any of these is missing or malformed. Nothing has a default price or model.
2. Restart the server.
3. In the app, on the controlling phone, turn AI on (AI settings). Only the controller consults; other phones read the shared result.
4. Watch Activity › Care › Learning → *AI consultations*. It shows each consultation with:
   - its reason;
   - provider and model;
   - what the phone's own tests made of each proposal;
   - the cost recorded by the server.

## What is never sent

- No credentials, keys or tokens.
- No device identifiers, location or names.
- No raw telemetry, and no bills.

Only allowlisted, rounded numbers and enums leave the installation. The server drops anything else before the provider sees it.
