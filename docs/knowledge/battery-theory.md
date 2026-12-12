# Battery theory (plain words)

Status: general knowledge. Anything with a number for THIS battery must come from the battery maker's datasheet or the owner. The owner's bank is known: 2 x Phoenix TX-2500, 12 V 230 Ah tall tubular flooded lead-acid, in series for 24 V, about 4 months old (see server/knowledge/system-profile.json). Maker charge/float/cut-off numbers still come from the Phoenix datasheet, not from guesses.

Sources (paraphrased, not copied):
- Battery University, BU-403 Charging Lead Acid: https://batteryuniversity.com/article/bu-403-charging-lead-acid
- Wevolver, LiFePO4 voltage chart: https://www.wevolver.com/article/lifepo4-voltage-chart-soc-voltages-for-32v12v24v48v-systems
- Analog Devices, fuel gauging LiFePO4: https://www.analog.com/en/resources/technical-articles/considerations-for-fuel-gauging-lithiumironphosphate-batteries.html
- Voltronic manual (setting defaults): see inverter-settings.md

## 1. Chemistry basics
- LiFePO4 (LFP, lithium iron phosphate): 3.2 V nominal per cell. Usually 8 cells in series for a 24 V bank (written 8S). Long cycle life, stable chemistry, almost flat voltage while in use. Usually has a BMS (battery management system) that protects it.
- Lead-acid (flooded, AGM, gel): 2 V per cell, 12 cells for 24 V. Cheaper. Does not like to stay half-empty. Flooded types need water top-up and sometimes equalisation. Sulfation (hard crystals on plates) grows when the battery stays undercharged.
- Other lithium (NMC and similar): higher voltage per cell (about 3.6-3.7 V nominal), voltage slopes more with charge. Needs its own settings. Do not treat like LFP.
- Same voltage number means different charge level in different chemistries. Always know the chemistry first.

## 2. State of charge (SOC) versus voltage
- Lead-acid: voltage tells you a lot when the battery rests. Voltage below about 2.05 V per cell for long periods risks sulfation (Battery University).
- LFP: the voltage curve is very flat in the middle (about 3.3 V per cell for a wide band of charge), then rises or falls sharply near full and near empty (Wevolver). So voltage is a poor fuel gauge.
- Voltage moves with load (sag when discharging), with charging (reads high just after charge, "surface charge"), with temperature, and with unbalanced cells.
- Better methods: count current in and out (coulomb counting, a shunt), and use the BMS value. Voltage-only SOC is a rough guess; the app should label it "estimate".
- Rest reading (no load, no charge, about 30 min or more) is the most honest voltage reading.

## 3. Charge stages
1. Bulk: constant current, voltage rises. Most of the energy goes in here.
2. Absorption (topping): voltage held, current falls. Fills the last part. For lead-acid, Battery University says the topping limit is roughly 2.30-2.45 V per cell, depending on type.
3. Float: lower voltage held to offset self-discharge. Flooded lead-acid floats at about 2.25-2.27 V per cell (Battery University). LFP usually needs little or no float; ask the maker.
4. Equalisation (flooded lead-acid, and only if the maker says so): deliberate higher voltage for a short time to even out cells. NEVER for lithium unless the maker says so.
These per-cell figures are teaching examples. They are not settings for the owner's battery.

## 4. C-rate
- C-rate = current divided by capacity. 100 Ah battery at 50 A = 0.5C. At 100 A = 1C.
- Higher C-rate means more heat and more wear. Makers give a maximum continuous charge and discharge C-rate (or amps).
- The inverter's max charge current should sit below the battery maker's limit. This is a datasheet question.

## 5. Depth of discharge (DoD) and cycle life
- DoD is how much of the capacity you use each cycle. Shallower cycles usually give more total cycles. This is true for all chemistries; the exact numbers depend on the product.
- Lead-acid: regular deep discharge shortens life a lot. LFP tolerates deeper discharge, but staying at 100% or 0% for long periods is still not ideal.
- Cycle-life numbers in advertising are measured under lab conditions (fixed temperature, gentle current). Real life is usually lower. Use the datasheet's table, not marketing text.

## 6. Temperature
- Heat speeds ageing for every chemistry.
- Lead-acid: charge voltage should be lowered when hot and raised when cold. Battery University gives about 3 mV per cell per degree C around 25 C. If you cannot compensate, choose the lower voltage.
- LFP: charging below 0 C can permanently damage cells (lithium plating). Most BMS units block cold charging. Many allow discharge to about -20 C, with less capacity (Wevolver). Charging is also limited at high temperature (about 45 C is common).
- Pakistani summer: a battery in a hot room or in sun ages faster. Ventilated, shaded, cool place is best.

## 7. Calibration drift
- Any SOC meter (BMS, inverter, app) slowly drifts because small current-measurement errors add up, and the flat LFP curve gives no clear reference except near full and near empty.
- Fix: let the battery reach full charge (and rest) regularly so the meter can re-learn the "100%" point. Some BMS also learn from a deep discharge. Follow the maker's advice.
- Treat the app's SOC as an estimate with error bars. Compare to a trusted reading from time to time.

## 8. Why top-balancing matters (lithium packs)
- Cells in series are never exactly equal. The BMS balances only a small current, and usually only near the top of charge.
- If the pack never reaches the balancing voltage, differences grow. One cell then hits the limit first and the BMS cuts charging early, so usable capacity shrinks.
- So a lithium bank should reach its full-charge voltage regularly and stay there for a while (hold time is the maker's number). Wevolver suggests balancing every few cycles. For daily solar use this often happens by itself on sunny days; in a long cloudy or load-shedding-heavy period it may not.

## 9. Safe ranges
- Safe voltage and current limits belong to the battery maker. They differ by product.
- Examples of what to look for on a datasheet: charge voltage, float voltage (or "no float"), low-voltage cut-off, max charge current, max discharge current, allowed temperature for charge and for discharge, balancing voltage.

## 10. NEVER guess
Never guess, estimate from similar batteries, or take from a forum: charge voltage, float voltage, cut-off voltage, max charge current, max discharge current, temperature limits, equalisation use. Ask the owner for the datasheet (or the BMS label), or mark "unknown, ask owner". A wrong number can ruin a battery or cause a fire. Rules in decision-rules.md that involve limits are flagged `needs_owner_or_datasheet: true`.
