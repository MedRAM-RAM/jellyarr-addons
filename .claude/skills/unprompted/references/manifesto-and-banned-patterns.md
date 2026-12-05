# The Unprompted Manifesto & Banned Patterns

## Why AI Websites Look "Prompted"
Language models trained on millions of boilerplate Tailwind templates, Dribbble shots, and generic SaaS landing pages converge toward statistical averages. Without explicit creative constraints, an agent defaults to the safest median: indigo-violet gradients, centered hero stacks, three symmetrical icon cards, weight-600 `Inter`, and vague marketing superlatives.

Human-crafted design works in the opposite direction: **subtraction, specificity, tension, and proportion**. Every element earns its pixel budget or gets deleted.

---

## 1. Color & Surface Bans

| Banned AI Slop Pattern | Why It Fails | Unprompted Replacement |
| :--- | :--- | :--- |
| **Indigo / Purple / Pink Gradients** (`from-indigo-500 via-purple-500 to-pink-500`, `#6366f1`, `#8b5cf6`, `#a855f7`) | The #1 visual fingerprint of unedited LLM output across 2023–2026. | Choose domain-grounded accents: vermilion (`#d9381e`), signal cobalt (`#1d4ed8`),oxidized forest (`#1f5c48`), burnt ochre (`#b85d19`), or stark monochrome ink. |
| **Rainbow Gradient Headings** (`bg-clip-text text-transparent bg-gradient-to-r`) | Cheapens typographic authority and harms contrast legibility. | Let proportion, weight contrast, or an italic serif word carry emphasis in solid high-contrast ink. |
| **Floating Blur Blobs / Glow Orbs** (`blur-3xl rounded-full opacity-30 absolute`) | Fills empty space with visual noise instead of composition. | Use clean architectural grid lines (`1px` hairlines), subtle paper grain (`<= 2.5%` opacity), or intentional negative space. |
| **Gratuitous Glassmorphism** (`backdrop-blur-md bg-white/10` stacked on cards, navs, badges, modals) | Turns hierarchy into milky soup and degrades GPU scrolling performance. | Reserve translucency strictly for a single sticky top bar or floating command palette; keep content surfaces crisp and opaque. |
| **Muddy Slate Dark Mode** (`#0f172a` / `bg-slate-900` paired with neon cyan/purple borders) | Looks like a default documentation template. | Use warm obsidian (`#111110`), carbon (`#141413`), or deep mineral (`#0d1210`) with warm bone foregrounds (`#eceae4`) and `1px` `rgba(255,255,255,0.09)` hairlines. |
| **Clinical Glare Light Mode** (`#ffffff` canvas with `#000000` text and harsh `#e5e7eb` gray boxes) | Feels sterile and uncalibrated. | Tint both canvas and ink: warm paper (`#f7f5f0` or `#faf9f6`) paired with deep charcoal ink (`#171614`). |

---

## 2. Layout & Structural Bans

| Banned AI Slop Pattern | Why It Fails | Unprompted Replacement |
| :--- | :--- | :--- |
| **The Default SaaS Hero Stack**: `[✨ Pill Badge] -> [Centered 2-line H1] -> [Centered Gray Subtitle] -> [2 Centered Buttons] -> [3 Equal Icon Cards]` | Immediately recognizable as a zero-thought template regardless of brand. | Use an **asymmetric 2-column split** (`7fr / 5fr`), an **editorial masthead** with left-aligned headline + metadata rail, or lead directly with a **functional interactive artifact**. |
| **The 3-Column Icon-in-Circle Card Prison** (`rounded-2xl shadow-lg p-6` + `w-12 h-12 rounded-xl bg-indigo-500/10` icon) | Treats every unequal product capability with identical visual weight. | Use a **shared-hairline matrix** (`gap: 1px`), an **asymmetric feature showcase** (one primary visual + two concise secondary specs), or a **numbered editorial index** (`01`, `02`, `03`). |
| **Unmotivated Bento Grids** (random `col-span-2` boxes stuffed with fake mini-charts and decorative icons) | Decoration disguised as information architecture. | Only use multi-span grids when each cell displays genuinely distinct data scales or real interactive states. |
| **Uniform Padding Rhythm** (`py-16` on every single section from top to bottom) | Creates monotonous vertical pacing ("pancake stacking"). | Vary vertical cadence deliberately: tight transitions between related proofs (`2.5rem`), expansive breathing room before major narrative pivots (`6rem–9rem`). |
| **Nested Card-Inside-Card-Inside-Card** | Multiplies borders and padding until content is suffocated. | Flatten containers: group inner items using whitespace, `1px` horizontal dividers, or subtle surface tint shifts without shadows. |

---

## 3. Typography & Hierarchy Bans

| Banned AI Slop Pattern | Why It Fails | Unprompted Replacement |
| :--- | :--- | :--- |
| **Uncalibrated Single-Font Soup** (`Inter` or `Roboto` at `font-semibold` for H1, H2, H3, nav, buttons, and cards) | Flattens voice and forces size alone to do all hierarchy work. | Pair contrasting voices (e.g., *Instrument Serif / Fraunces / Newsreader* for display + *Plus Jakarta Sans / Geist / Inter Tight* for UI + *JetBrains Mono / IBM Plex Mono* for metadata). |
| **Loose Tracking on Large Display Text** (`text-5xl`–`text-7xl` at `letter-spacing: 0`) | Large glyphs look gapped and amateurish without optical tightening. | Apply `letter-spacing: -0.025em` to `-0.04em` (`tracking-tight` / `tracking-tighter`) and `line-height: 0.98` to `1.1` on display headings. |
| **Full-Width Body Paragraphs** (`1000px+` wide `<p>` tags stretching across containers) | Causes eye fatigue on line return. | Constrain prose strictly between `58ch` and `68ch` (`max-width: 65ch`). |
| **Proportional Figures in Data & Pricing** | Columns jitter horizontally and numbers fail to align vertically. | Enforce `font-variant-numeric: tabular-nums` (`tabular-nums`) on all prices, stats, counters, timers, and table cells. |
| **Orphaned Single-Word Last Lines on Headlines** | Breaks visual balance of hero statements. | Apply `text-wrap: balance` on headings and `text-wrap: pretty` on body paragraphs. |

---

## 4. Motion & Interaction Bans

| Banned AI Slop Pattern | Why It Fails | Unprompted Replacement |
| :--- | :--- | :--- |
| **`transition-all`** (`transition: all 0.3s ease`) | Animates layout properties (`width`, `height`, `padding`), causing jank on resize/state change. | Explicitly transition GPU/compositor-friendly properties (`transform`, `opacity`, `background-color`, `border-color`, `color`). |
| **Rubbery Card Hover Scale** (`hover:scale-105` or `hover:scale-110` on entire cards) | Feels toy-like and blurs subpixel text rendering during hover. | Shift border contrast (`var(--border-strong)`), nudge a directional arrow `2px–3px`, or lift subtly by `translateY(-1px)` at `160ms`. |
| **Missing Active / Focus States** | Makes interactive controls feel lifeless and inaccessible. | Include `active:translate-y-[1px]` tactile press feedback and crisp `:focus-visible` `2px` offset rings. |
| **Unconditional Motion** | Violates accessibility for vestibular-sensitive users. | Wrap non-essential motion or reset durations inside `@media (prefers-reduced-motion: reduce)`. |

---

## 5. Copywriting, Microcopy & Placeholder Bans

### Strictly Banned Phrases
Never write any of the following words or phrases in headings, subheadings, badges, or feature descriptions:
- *"Supercharge your..."* / *"Turbocharge..."*
- *"Unlock the power of..."* / *"Unleash..."*
- *"Seamlessly integrate..."* / *"Effortlessly..."*
- *"Revolutionize"* / *"Game-changing"* / *"Paradigm shift"*
- *"Next-generation"* / *"Cutting-edge"* / *"State-of-the-art"*
- *"Elevate your..."* / *"Empowering teams to..."*
- *"All-in-one platform for modern teams"*
- *"✨ Introducing..."* / *"Built for the future of..."*

### Strictly Banned Content Habits
1. **Emoji Crutches**: Never prefix headings, pill badges, or feature bullets with `✨`, `🚀`, `⚡`, `🔒`, `🔥`, `💡`, or `🎯`. If an icon is truly functional, use a crisp `1.5px`-stroke SVG or a typographic index (`01`, `02`, `—`).
2. **Fake Social Proof**: Never invent `"Trusted by 10,000+ developers"`, `"4.9/5 from 2,000 reviews"`, or fake greyed-out Fortune 500 logo bars unless supplied by the user.
3. **Placeholder Slop**: Never leave `"Lorem ipsum"`, `"Acme Corp"`, `"John Doe"`, `"Jane Smith"`, `"user@example.com"`, or `"Feature One / Feature Two"` in any screen. Write realistic, domain-accurate sample records (e.g., real HTTP latencies `14.2 ms`, realistic filenames `invoice_2026_q4.pdf`, concrete actions `Export CSV (418 rows)`).
4. **Vague Repeated CTAs**: Replace generic `"Get Started"` / `"Learn More"` repeated four times per page with concrete outcomes (`"Read the specification"`, `"Inspect live demo"`, `"Run local CLI"`, `"Start 14-day workspace"`).

---

## Pre-Delivery Self-Check (5 Questions)
Before showing a UI to the user, ask:
1. If I blur my eyes to 25%, is there **one clear focal anchor**, or three competing boxes of equal weight?
2. Could a stranger guess in 2 seconds that an AI generated this page? If yes, **which element gave it away**—and have I removed it?
3. Are surfaces separated primarily by **space, typography, and `1px` hairlines** rather than drop-shadow cards?
4. Does every headline state a **verifiable capability or concrete claim** without adjectives like *seamless*, *next-gen*, or *powerful*?
5. Did `node scripts/slop-audit.mjs` return **Grade A** with zero errors?
