# Solar and grid patterns (general)

Status: general knowledge. Pakistani tariff rules change often; treat money rules as "verify with the current bill or NEPRA/IESCO notices". Nothing here is advice about the owner's own account.

Sources (news, check dates):
- Dawn, solar rules backlash: https://www.dawn.com/news/1972605
- Daily Pakistan, protected vs non-protected 200 units (2026): https://en.dailypakistan.com.pk/03-Aug-2026/protected-vs-non-protected-electricity-rates-in-pakistan-for-200-units-2026-update
- Bol News, protected-consumer subsidy ending (reported 2024 article): https://bolnews.com/pakistan/govt-abolishes-category-of-protected-electricity-consumers
- Tribune, NEPRA fixed charges: https://tribune.com.pk/story/2591943/nepra-weighs-fixed-monthly-charges-for-small-power-consumers-after-net-metering-changes
- Battery University BU-403: https://batteryuniversity.com/article/bu-403-charging-lead-acid

## PV output
- Weather: clouds can cut output a lot (often by more than half; thick cloud or dust haze more). Clear-sky output peaks near midday.
- Season: summer gives long days, winter shorter days and a lower sun. In Pakistan, monsoon (Jul-Sep) brings many cloudy days; winter fog in the north and Punjab can cut output for days.
- Temperature: panels lose some power when hot (typically a few tenths of a percent per degree C above 25 C; check the panel datasheet). So the best output is often cool, clear spring days, not the hottest day.
- Soiling: dust and bird droppings reduce output. Dusty seasons (pre-monsoon) can cost 5-15% or more until cleaned; rain cleans partly. Clean in the morning or evening, not on hot glass.
- Shading: a small shadow on one panel can cut a whole string. Check for new shade (tree, building, water tank).
- Degradation: panels slowly lose output each year (small, datasheet gives a figure).
- Clipping: if the array is bigger than the inverter's PV input, midday output is capped. Not a fault.
- Sudden drop in output on a clear day = suspect soiling, shade, a tripped breaker or a fault. Alert the owner; do not diagnose electrical faults remotely.

## Grid issues in Pakistan (general)
- Voltage swings: low voltage in evening peak and summer, high voltage at night in some feeders. Inverters have input voltage windows; outside them the inverter may switch to battery or refuse the grid. Narrow windows can cause frequent switching.
- Load shedding: planned and unplanned cuts, often longer in summer and in rural feeders. Patterns repeat by time of day and feeder. Learn the pattern from the app's own outage log before planning battery reserve.
- Return of grid: sudden voltage surge or dip at the moment of return is common. Gentle charge current and a short wait before reconnecting help equipment.
- Grid frequency drift: generator and weak grid frequency can vary; inverter may reject.

## IESCO slabs and the 170/200-unit effect (general only)
- Domestic bills in Pakistan use slabs: a household that stays below a unit threshold is charged much lower rates; crossing it moves ALL or part of the units to higher rates, depending on the rule. The "protected consumer" idea (about 200 units for six months, earlier 170 units in some periods) meant a big cost jump for crossing it.
- Reports during 2024-2026 describe changes and abolition debates (see sources). Rules change. Verify the current rule with the bill or an official notice.
- Effect on the app: keeping monthly grid units low can matter a lot financially near a threshold. The app can show "units this month vs threshold" only if the owner enters the threshold.
- Net metering and fixed charges also changed in recent years; do not give firm advice, say "check current NEPRA rules".

## Sizing rules of thumb
- Daily energy need (kWh) = sum of load power x hours. Add 20-30% margin.
- PV size (kW) roughly = daily need divided by peak-sun-hours (often 4-5.5 in much of Pakistan, less in winter/cloud), then divided by about 0.75 for losses.
- Battery size (kWh) = night and outage load energy / usable fraction (depth of discharge allowed by the maker). Add margin for cold and age.
- Inverter size: must cover the largest start-up surge (compressors, pumps, motors can pull 3-7 times running power briefly).
- Charge current: battery capacity (Ah) x allowed C-rate. Limit number is from the battery datasheet.
- Check the PV array voltage and current against the inverter's PV input limits (datasheet).
