# Hybrid inverter settings (plain words)

Status: general, with notes for Voltronic/Axpert-style inverters (Inverex Yukon is sold in this family, but the exact model menu may differ). Every program number below is a "verify with manual" item. Check the Inverex Yukon 3.2 kW manual before using any number. The app does not change inverter settings in this knowledge base; the owner changes settings.

Sources:
- Voltronic Axpert VM IV manual (program list and defaults, paraphrased): https://voltronicpower.com/content/download/Manual/Axpert%20VM%20IV-4K6K-TWIN-Off-grid-manual-20220629.pdf
- Battery University BU-403 (stages): https://batteryuniversity.com/article/bu-403-charging-lead-acid
Note: that manual's text is inconsistent about equalisation program numbers (it names two sets). This shows why the owner's own manual must be checked.

## Setting families

1. Output source priority (Voltronic program 01 in that manual; VERIFY)
   - Utility first (grid first): the grid feeds the load; battery is a backup. Solar charges the battery.
   - Solar first: solar feeds the load, grid fills the gap, battery used only when grid fails.
   - SBU (solar, battery, utility): solar first, then battery, grid only if battery is low. Saves grid units, uses battery more.
   - Trade-off: SBU lowers grid use but cycles the battery daily. With a small bank or a weak BMS, a grid-first mode in cloudy weeks can protect the battery.
2. Charger source priority (program 16; VERIFY)
   - Solar first / Solar and utility / Only solar.
   - "Only solar" never charges from grid: cheapest and gentlest, but the battery may stay low in cloudy weeks.
   - "Solar and utility" is the safety net, but costs grid units and can overload a weak grid or a small generator.
3. Max charge current (program 02) and max grid (utility) charge current (program 11) (VERIFY)
   - Total charge current is limited by the battery maker (C-rate), not by the inverter. Grid charge current is a part of the total.
   - Lower current is gentler and keeps lower grid draw during load shedding return. Higher is faster but heats the battery. Number = datasheet question.
4. Battery type (program 05; VERIFY)
   - Options include AGM, flooded, user-defined, and lithium choices (some with communication to the battery, some not). Choosing the wrong type loads the wrong voltages.
   - "User-defined" opens the bulk and float voltage settings, so the user is responsible for correct numbers.
5. Back-to-grid voltage and back-to-battery voltage (programs 12 and 13; used in SBU mode; VERIFY)
   - Back-to-grid: when battery falls to this level the inverter moves the load to grid.
   - Back-to-battery: when battery recovers to this level the load returns to the battery.
   - Keep a clear gap between the two, or the inverter flips back and forth. For lithium with communication, these can be SOC percentages.
6. Low cut-off voltage (program 29; VERIFY)
   - Level where the inverter stops using the battery. Protects against deep discharge. Too low hurts the battery; too high wastes capacity. Number from datasheet or BMS.
7. Bulk and float voltage (programs 26 and 27; VERIFY)
   - Bulk (absorption) is the fill-up voltage. Float is the hold voltage. Manual defaults for a 24 V model are shown in the manual (for AGM-style defaults); they are NOT automatically right for lithium. Use the battery maker's numbers.
8. Equalisation (programs around 30-36; VERIFY; the manual's numbering is unclear)
   - Only for batteries whose maker allows it (flooded lead-acid typically). It uses a higher voltage on a schedule. Off by default in the manual. Leave OFF for lithium and sealed batteries unless the maker says otherwise.

## How settings interact
- Output priority + back-to-grid/back-to-battery + cut-off make the "battery use ladder". Order must always be: cut-off < back-to-grid < back-to-battery.
- Charger priority + max charge current decide how fast and from where the battery fills. Lower max current plus "only solar" = slow, cheap, gentle.
- Battery type decides which bulk/float/cut-off values are valid. Change type first, then re-check all voltages.
- If the battery has a BMS with communication, the BMS limits can override the inverter. Without communication, the inverter does not know the BMS state; the BMS may disconnect suddenly. Check how it is connected.
- Load shedding: when grid returns, the charger can pull a lot of grid power at once. A lower grid charge current reduces voltage dips and stress on a weak supply.

## Typical safe trade-offs (general, not numbers)
- Prefer the gentler option when unsure: lower charge current, no equalisation, wider gap between back-to-grid and back-to-battery.
- Keep a reserve for evening load shedding rather than running to cut-off every night.
- Change one setting at a time and watch for a few days; keep a note of old values.

## Voltronic-style notes with warnings
- Defaults for 24 V and 48 V models differ. Do not copy from a 48 V manual.
- Menu numbers and option names vary by model and firmware. VERIFY WITH MANUAL.
- This repo's docs say the Inverex Yukon 3.2 kW is 24 V and is read through the Smart Solar API. Owner changes settings; the app only suggests.
