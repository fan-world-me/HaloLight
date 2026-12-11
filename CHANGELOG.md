# Changelog

## Unreleased

-   New: own rhythm for Bluetooth headphones (long-press menu → "Ритм для Bluetooth-наушников"). The vendor rhythm gets stuck on the A2DP route until reboot, so while music plays over Bluetooth the ring is driven by the app itself (`Visualizer` spectrum → ring colour) with an adjustable delay for A2DP latency. Speaker and wired output keep the vendor rhythm; vendor whitelist is suspended only while the own rhythm is running
-   Fixed: "Перезапустить ритм" button had its icon stuck to the left edge, making the label look off-center — icon removed, button now matches the other glass buttons
-   Ring brightness slider in the long-press menu (system `lamp_effect_brightness`, live while dragging)
-   White preview flash is cleared after the finger is released and rhythm lighting is restarted
-   Redesigned menu: glass buttons with depth, spring/press animations, shape-morphing duration chips, staggered entrance, animated header ring
-   New docs: `docs/BRIGHTNESS.md`
-   Research documentation
