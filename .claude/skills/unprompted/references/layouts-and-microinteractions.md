# Layouts & Micro-Interactions Reference

Replace predictable AI templates (both 1st-gen purple SaaS stacks and 2nd-gen `ALL CAPS // SLASH` beige boxes) with calm, product-honest structure and crisp controls.

---

## 1. Pattern: Full-Bleed Art-Directed Hero (`DESIGN.md` Driven)
**Replaces**: Centered `[✨ Sparkle Pill] + [Rainbow H1] + [2 Neon Buttons]` AND fake side-panel `● SYSTEM LIVE` status boxes.

When `DESIGN.md` provides photography or bespoke illustration, let one honest headline and one primary action sit cleanly in the quietest tonal zone of the artwork, paired with project-specific navigation.

```html
<header class="hero-canvas">
  <nav class="hero-nav" aria-label="Primary">
    <a href="/" class="wordmark">/unprompted</a>
    <div class="nav-center">
      <a href="#rules">Rules</a>
      <a href="#skills">Skills</a>
      <a href="#agents">Agents</a>
      <a href="#guide">Guide</a>
    </div>
    <a href="#install" class="nav-pill">Install unprompted</a>
  </nav>

  <div class="hero-focal">
    <h1>Rules and direction for AI coding agents</h1>
    <p>
      A session filter across UI, copywriting, accessibility, mobile layout, and code.
      36 rules, seven on-demand skills, and zero generic slop.
    </p>
    <div class="command-pill">
      <code>npx github:mocasus/unprompted</code>
      <button type="button" aria-label="Copy install command">Copy</button>
    </div>
  </div>
</header>
```

---

## 2. Pattern: Workspace-First or Structured Table (Instead of 3 Feature Cards)
**Replaces**: Three equal `rounded-2xl shadow-lg` icon cards OR `01 / ALL CAPS` 3-box filler blurbs.

When presenting multiple capabilities, releases, or specifications, use a real data table or clean horizontal rows where every column carries concrete information rather than decorative padding.

```css
.spec-row {
  display: grid;
  grid-template-columns: 11rem minmax(0, 1fr) auto;
  align-items: baseline;
  gap: 1.5rem;
  padding-block: 0.95rem;
  border-bottom: 1px solid var(--border-hairline);
  font-variant-numeric: tabular-nums;
  transition: background-color 150ms cubic-bezier(0.22, 1, 0.36, 1);
}

.spec-row:hover {
  background-color: var(--bg-subtle);
}
```

---

## 3. Machined Tactile Buttons, Keycaps & Spring Choreography

1. **Bevel & Rim Lighting**: Replace lifeless single-hex button rectangles with subtle top specular highlights (`inset 0 1px 0 rgba(255,255,255,0.22)`), crisp `1px` outer bezels, and tight contact shadows.
2. **Concentric Keycaps (`R_outer = R_inner + padding`)**: Nest `<kbd>` shortcut hints cleanly inside action buttons.
3. **Spring & Settle Curves**: `cubic-bezier(0.22, 1, 0.36, 1)` (`140ms–180ms`) for press/hover; `cubic-bezier(0.16, 1, 0.3, 1)` (`220ms–280ms`) for sliding pill indicators and status toasts. Never write `transition: all`.

```css
.btn-machined {
  display: inline-flex;
  align-items: center;
  gap: 0.55rem;
  padding: 0.55rem 0.65rem 0.55rem 0.95rem;
  border-radius: 9px;
  border: 0;
  background: linear-gradient(180deg, #2b2927 0%, #161514 100%);
  color: #fcfbf8;
  font-weight: 600;
  box-shadow: var(--shadow-btn-primary);
  transition:
    transform 120ms var(--ease-out-quart),
    box-shadow 140ms var(--ease-out-quart),
    filter 140ms var(--ease-out-quart);
}

.btn-machined:hover {
  filter: brightness(1.06);
}

.btn-machined:active {
  transform: translateY(1px) scale(0.985);
}

.btn-machined kbd {
  padding: 0.15rem 0.42rem;
  border-radius: 5px;
  font-family: var(--font-mono);
  font-size: 0.72rem;
  background: rgba(255, 255, 255, 0.12);
  box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.16), 0 1px 1px rgba(0, 0, 0, 0.28);
}

.btn-Machined:focus-visible,
.btn-machined:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
}

@media (prefers-reduced-motion: reduce) {
  *, *::before, *::after {
    animation-duration: 0.01ms !important;
    animation-iteration-count: 1 !important;
    transition-duration: 0.01ms !important;
    scroll-behavior: auto !important;
  }
}
```
