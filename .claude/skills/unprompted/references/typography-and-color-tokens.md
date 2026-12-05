# Typography & Color Tokens Reference

Use these token systems and typographic formulas to establish a distinct visual identity before writing component markup.

---

## 1. Curated Tinted Palettes (Zero Neon Slop)

Never pair `#ffffff` directly with `#000000` or default to `#0f172a` slate + `#6366f1` indigo. Pick **one** palette direction below (or derive an equivalent tinted neutral scale in OKLCH) and stick to a `90% neutral / 10% accent` budget.

### Direction A — Warm Editorial Paper (Light)
Best for: publishing, studio portfolios, knowledge tools, consumer craft, research products.
```css
:root {
  --bg-canvas: oklch(0.973 0.007 85);       /* #f7f5f0 — warm paper */
  --bg-surface: oklch(0.991 0.004 85);      /* #fdfcfa — elevated sheet */
  --bg-subtle: oklch(0.946 0.010 82);       /* #efece4 — recessed well */
  --fg-primary: oklch(0.205 0.012 65);      /* #181614 — warm carbon ink */
  --fg-secondary: oklch(0.415 0.014 68);    /* #524e48 — secondary prose */
  --fg-muted: oklch(0.565 0.012 70);        /* #78736b — metadata & captions */
  --border-hairline: oklch(0.205 0.012 65 / 0.12);
  --border-strong: oklch(0.205 0.012 65 / 0.26);
  --accent: oklch(0.545 0.195 32);          /* #d43d22 — editorial vermilion */
  --accent-fg: oklch(0.985 0.005 85);
}
```

### Direction B — Architectural Obsidian (Dark)
Best for: developer tools, infrastructure, precision instruments, observability, audio/video hardware UIs.
```css
:root {
  --bg-canvas: oklch(0.165 0.005 80);       /* #0f0f0e — warm obsidian */
  --bg-surface: oklch(0.205 0.006 80);      /* #171715 — instrument panel */
  --bg-subtle: oklch(0.242 0.007 80);       /* #20201d — active row / well */
  --fg-primary: oklch(0.935 0.008 85);      /* #eceae3 — bone white */
  --fg-secondary: oklch(0.735 0.010 82);    /* #aca89f — secondary label */
  --fg-muted: oklch(0.555 0.009 80);        /* #77746d — muted spec */
  --border-hairline: oklch(0.935 0.008 85 / 0.10);
  --border-strong: oklch(0.935 0.008 85 / 0.24);
  --accent: oklch(0.765 0.155 75);          /* #e09f24 — phosphor amber */
  --accent-fg: oklch(0.165 0.005 80);
}
```

### Direction C — Swiss Mineral & Forest (Light)
Best for: fintech, climate/energy, logistics, B2B operations, institutional platforms.
```css
:root {
  --bg-canvas: oklch(0.972 0.005 155);      /* #f4f6f4 — mineral chalk */
  --bg-surface: oklch(0.993 0.002 155);     /* #fcfdfc — crisp ledger */
  --bg-subtle: oklch(0.942 0.008 155);      /* #e9edea — table header well */
  --fg-primary: oklch(0.210 0.018 160);     /* #111a16 — deep pine ink */
  --fg-secondary: oklch(0.410 0.020 160);   /* #42514a — body secondary */
  --fg-muted: oklch(0.560 0.016 160);       /* #6b7a73 — index caption */
  --border-hairline: oklch(0.210 0.018 160 / 0.12);
  --border-strong: oklch(0.210 0.018 160 / 0.26);
  --accent: oklch(0.435 0.105 162);         /* #175c47 — oxidized emerald */
  --accent-fg: oklch(0.985 0.003 155);
}
```

### Direction D — Industrial Cobalt & Stone (Light)
Best for: engineering specs, analytics, documentation portals, technical SaaS, civic systems.
```css
:root {
  --bg-canvas: oklch(0.968 0.003 250);      /* #f4f5f7 — architectural drafting paper */
  --bg-surface: oklch(0.995 0.001 250);     /* #fdfefe — card sheet */
  --bg-subtle: oklch(0.938 0.005 250);      /* #e8eaee — code/spec surface */
  --fg-primary: oklch(0.195 0.015 255);     /* #11141a — drafting ink */
  --fg-secondary: oklch(0.415 0.016 255);   /* #464c56 — body secondary */
  --fg-muted: oklch(0.565 0.014 255);       /* #6f7682 — muted index */
  --border-hairline: oklch(0.195 0.015 255 / 0.12);
  --border-strong: oklch(0.195 0.015 255 / 0.26);
  --accent: oklch(0.495 0.195 260);         /* #1c4ed8 — international signal cobalt */
  --accent-fg: oklch(0.990 0.002 250);
}
```

---

## 2. Curated Font Pairings

Always combine contrasting structural roles: **Display Voice** + **Interface/Body Voice** + **Technical Metadata Voice**.

| Archetype | `--font-display` | `--font-sans` | `--font-mono` | Character |
| :--- | :--- | :--- | :--- | :--- |
| **Editorial Authority** | `'Instrument Serif'`, `'Newsreader'`, or `'Fraunces'` | `'Plus Jakarta Sans'` or `'DM Sans'` | `'JetBrains Mono'` | High-contrast literary warmth paired with crisp modern UI |
| **Swiss Technical** | `'Space Grotesk'` or `'Archivo'` | `'IBM Plex Sans'` | `'IBM Plex Mono'` | Engineered, industrial, zero-nonsense clarity |
| **Precision Product** | `'Inter Tight'` or `'Geist'` (weight 600, `-0.035em`) | `'Geist'` or `'Public Sans'` | `'Geist Mono'` or `'Fira Code'` | Dense, razor-sharp instrument aesthetics |
| **Humanist Craft** | `'Playfair Display'` or `'Cormorant Garamond'` | `'Source Sans 3'` or `'Work Sans'` | `'Space Mono'` | Tactile, museum-catalogue poise |

---

## 3. Fluid Optical Type Scale (`clamp()`)

Large display text requires **tighter tracking and tighter leading**; small uppercase metadata requires **wider tracking**.

```css
:root {
  --text-xs: clamp(0.72rem, 0.70rem + 0.10vw, 0.78rem);
  --text-sm: clamp(0.84rem, 0.81rem + 0.15vw, 0.92rem);
  --text-base: clamp(0.97rem, 0.94rem + 0.18vw, 1.06rem);
  --text-lg: clamp(1.14rem, 1.08rem + 0.30vw, 1.30rem);
  --text-xl: clamp(1.42rem, 1.28rem + 0.65vw, 1.80rem);
  --text-2xl: clamp(1.90rem, 1.60rem + 1.35vw, 2.65rem);
  --text-display: clamp(2.45rem, 1.90rem + 2.65vw, 4.15rem);
}

.heading-display {
  font-family: var(--font-display);
  font-size: var(--text-display);
  line-height: 1.03;
  letter-spacing: -0.032em;
  font-weight: 500;
  text-wrap: balance;
}

.heading-section {
  font-family: var(--font-display);
  font-size: var(--text-2xl);
  line-height: 1.10;
  letter-spacing: -0.025em;
  font-weight: 500;
  text-wrap: balance;
}

.eyebrow-meta {
  font-family: var(--font-mono);
  font-size: var(--text-xs);
  line-height: 1.2;
  letter-spacing: 0.08em;
  text-transform: uppercase;
  color: var(--fg-muted);
}

.prose-measure {
  max-width: 64ch;
  line-height: 1.62;
  text-wrap: pretty;
}

.numeric-data {
  font-variant-numeric: tabular-nums lining-nums;
}
```

---

## 4. Concentric Border Radius & Hairline Discipline

1. **Avoid Balloon Corners**: Default to sharp architectural radii (`0px`, `4px`, `6px`, or `10px`) rather than putting `rounded-2xl` (`16px`) or `rounded-3xl` (`24px`) on everything.
2. **Concentric Nesting Formula**: Whenever an inner element with radius `R_inner` sits inside a container with padding `P`, calculate:
   ```css
   --radius-inner: 6px;
   --container-pad: 8px;
   --radius-outer: calc(var(--radius-inner) + var(--container-pad)); /* 14px */
   ```
   Using the same `rounded-xl` on both parent and child creates awkward optical pinching at the corners.
3. ** Contrast Targets**:
   - Primary text against canvas/surface: `>= 7:1` (WCAG AAA feel).
   - Secondary prose against canvas/surface: `>= 4.5:1` (WCAG AA).
   - Hairlines: subtle (`10%–14%` ink alpha) at rest; crisp (`24%–32%` ink alpha) on interactive hover/focus.
