# Stitch UI/UX Design Reference

The entire Operations Console UI/UX was designed in **Stitch**:
- **Project:** Order Fulfillment Ops Console (`projects/6798504767863943196`)
- **URL:** https://stitch.google.com/projects/6798504767863943196
- **Artifacts generated:**
  1. `DESIGN.md` — Light-neutral technical minimalism design system (`#F6F7F9` canvas, `#FFFFFF` surfaces, `#E2E6EC` hairline borders, `#0F172A` primary, `#1D4ED8` accent, `Inter` + `JetBrains Mono` with `tabular-nums`, semantic status badges)
  2. `Orders & Live Event Timeline` (`1440×1024`)
  3. `Inventory Levels` (`1440×1024`)
  4. `Dead Jobs (DLQ)` (`1440×1024`)
  5. `Demo Controls` (`1440×1024`)

`src/styles.css` and `src/App.tsx` implement these tokens and layouts directly with zero external UI component library.
