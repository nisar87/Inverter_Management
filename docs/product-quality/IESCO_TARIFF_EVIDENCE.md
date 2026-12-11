# IESCO domestic tariff evidence — 9 December 2026

## Primary sources and supported scope

1. [IESCO Tariff Guide](https://iesco.com.pk/index.php/tariff-guide), S.R.O. 279(I)/2026, February 2026, accessed 9 December 2026. The A-1 residential consumer table gives the GoP applicable energy rates and per-kW/month fixed rates. It explicitly limits previous-slab benefit to protected residential customers, excludes lifeline customers from it, bases non-ToU fixed charges on sanctioned load, and states minimum monthly charges for connections without applicable fixed charges. This official HTML source is the rate transcription source.
2. [Ministry of Energy notification S.R.O. 279(I)/2026](https://nepra.org.pk/tariff/Tariff/Notifications/2026/02%20Feb/S.R.O.%20279%281%292026%20dated%2012-02-2026.pdf), dated 12 February 2026, immediately notifying NEPRA's 11 February decision and modifying January notifications 41–52(I)/2026. Extracted decision/table agrees with the official IESCO rates. PDF screenshot requests for pages 1 and 5 failed (web source inaccessible for image rendering); this is text corroboration, not visual verification of the signed page. No PDF was committed.
3. [NEPRA IESCO tariff decision index](https://nepra.org.pk/tariff/Distribution%20IESCO.php) indexed through 5 December 2026. Later entries concern fuel/quarterly adjustments and other categories, not a replacement A-1 residential base table in the results obtained. The index could not be opened directly on follow-up; don't imply all possible notices were exhaustively reviewed. Recheck tariff sources before enabling actual estimates or extending the supported range.
4. [IESCO notification S.R.O. 1158(I)/2025](https://nepra.org.pk/tariff/Tariff/Notifications/2025/07%20Jul/SRO%201158%2001-07-2025%20IESCO.pdf#page=45), 1 July 2025, Part II A-1 definitions. Historical source distinguishes lifeline single-phase up to 1 kW with <=100 units over preceding 12 months and current month, protected non-ToU <=200 kWh consistently in past six months, other non-ToU unprotected. [CY2026 GEPCO supply determination](https://nepra.org.pk/tariff/Tariff/Ex-WAPDA%20DISCOS/2026/TRF%20620%20GEPCO%20FOR%20DETERMINATION%20OF%20SUPPLY%20TARIFF%2007-01-2026%20273-80.PDF#page=58) repeats the uniform definitions. The directly requested IESCO January 2026 S.R.O. 45 PDF did not open; historical terms are corroboration, not verified actual customer classification. IESCO 2026 terms, bill-month mapping, identity continuity and billing evidence still need confirmation before inferring actual categories. Screenshot attempt of 2025 PDF also failed.
5. [NEPRA excessive billing inquiry](https://nepra.org.pk/publications/NEPRA%20Excessive%20Billing%20Inquiry%20Report.pdf#page=13) and its 2024 billing directive evidence that pro-rata handling can alter category/slabs; no proration or abnormal reading-window rule implemented. [IESCO FPA list](https://iesco.com.pk/fpa-rates) retrieved older values only; the NEPRA index has separate more recent FPA and quarterly notices. Do not substitute prior-period amounts or zero for an unknown future levy.

## Code catalog

Only ordinary A-1(a), confirmed standard residential postpaid non-ToU supply below 5 kW (5 kW boundary excluded because ToU table starts there); normal monthly treatment independently confirmed, 28–31 days, entire reading window at or after 12 February 2026 and ending by 31 December 2026. The latter is an engineering support bound for CY2026, not a claimed legal expiry. The catalog does not assert that current rates continue after review date; a future-window scenario is conditional on no rate change. No February transition prorating, mixed tariff, net/bi-directional meter, prepaid, temporary, ToU or commercial charge calculation. Supplied category is an explicit scenario assumption, not a bill status determination.

| Scenario class | Upper kWh thresholds | PKR/kWh | Fixed PKR/kW/month |
|---|---|---|---|
| Lifeline | 50, 100 | 3.95, 7.74 | no fixed; PKR 75 single-phase minimum monthly customer charge |
| Protected | 100, 200 | 10.54, 13.01 | 200, 300 |
| Unprotected | 100, 200, 300, 400, 500, 600, 700, above | 22.44, 28.91, 33.10, 36.46, 38.95, 40.22, 41.85, 47.20 | 275, 300, 350, 400, 500, 675, 675, 675 |

Interpretation: protected first 100 units at first rate, remaining up to 200 at second. Other categories all usage at selected rate. Fixed rate from the selected band times independently known sanctioned load. Lifeline requires single-phase and <=1 kW; minimum is modelled as a floor on base charges. No phase/load inference from actual inverter settings. Zero consumption yields measured/modelled zero energy charge; fixed rate for zero non-lifeline units is not unambiguously given by the positive-unit rows and remains unknown. Unknown sanctioned load also leaves fixed and base unknown. The code bounds maximum modelled usage to 100,000 kWh (matching the existing reconciliation engineering bound), validates supported schedule intervals and uses exact decimal products with half-up rounding to paisa once per energy/fixed component. Fractional modeled kWh use mathematical thresholds, not asserted actual DISCO rounding or prorating.

## Excluded from all base scenarios

FPA, QTA, GST/other taxes and duty, surcharges, fees, arrears, credits, subsidy adjustments not already reflected in applicable rates, special bills and actual DISCO rounding are unresolved. No blanket tax percentage, fixed PTV fee, FPA rate, provincial duty or all-in payable estimate published. Actual bill component values (including negative credits, measured zero and unknown null) remain separate and unchanged. Review verified statutory sources and actual bill components before modelling those items; do not add a generic subsidy on top of already subsidized GoP applicable rates.

## Synthetic checks (not actual bills)

Assume standard monthly A-1(a) postpaid, 1.50 kW sanctioned load, class explicitly assumed, no unmodelled components:

| kWh | Protected energy only | Unprotected energy only |
|---:|---:|---:|
| 169 | PKR 1,951.69 | PKR 4,885.79 |
| 170 | PKR 1,964.70 | PKR 4,914.70 |
| 199 | PKR 2,341.99 | PKR 5,753.09 |
| 200 | PKR 2,355.00 | PKR 5,782.00 |
| 201 | Category not applicable | PKR 6,653.10 |

At 170–200 kWh both example fixed charges are PKR 450; at 201 unprotected example fixed charge PKR 525. These are conditional comparisons, not forecasts or promised savings. The 170 operational and 200 desired limits are not authority or eligibility rules.

## Integration limitation

BillDetails and confirmed BillRecord carry reading date, billed units, actual amount, historical classification (Unknown/Protected/Unprotected), optional readings/FPA/taxes/fees/subsidy, revision and provenance. They do NOT carry explicit actual billing-month treatment/proration, tariff code, sanctioned load/phase or lifeline classification. MeterRepository outlook is based on whole-house daily use for both meter scenarios and a next-reading date estimated as one month after the anchor; it is not an independently confirmed future meter allocation or exact bill cycle. Do not present either meter's projection as an actual bill. First core tariff module is standalone pure arithmetic only; no UI estimation, new queries, DB schema, provider call, worker or shared state changes. Next steps: confirmed per-meter/identity history qualification, bounded single-meter conditional projection and historical evidence review, read-only UI, plus integration request for missing contracts and corrected common authority gate.

## Final primary-source recheck — 9 December 2026

Rechecked the official [IESCO tariff guide](https://www.iesco.com.pk/tariff-guide) and [NEPRA IESCO decision index](https://nepra.org.pk/tariff/Distribution%20IESCO.php). The published applicable domestic base rates and fixed-charge table match the existing 279(I)/2026 catalog; no rate change made. The index now explicitly lists the December 8, 2026 forward-looking fuel adjustment notice S.R.O. 2353(I)/2026 for October–December. It is not a replacement base-rate table; the affected adjustment and billing treatment are still not modeled, and no complete payable total is implied. The existing source/interval/unknown-component caveats stand. No new signed PDF visual verification or actual owner eligibility established. Added a twelve-prior-month <=100 kWh history check (not legal lifeline status), and mandatory confirmed historical tariff version before reconciliation. Actual billed classification and confirmed bill amounts remain independent of these scenarios.
