---
name: "DHOOTA Design System"
description: "Calm, high-contrast Android emergency communication design system supporting SOS Mode and Carrier Mode."
---

## Overview

DHOOTA is an offline-first Android emergency communication application built around two distinct, immediately switchable operating modes: **SOS — Get Help** and **Carrier — Help Others**. The visual language is calm, human-centred, and trustworthy, inspired by the clear operational mode switching of Rapido and Rapido Captain while stripping away commercial clutter.

The default polarity is a crisp **Light Theme** anchored on `#F6F8FA` background surfaces and pure white `#FFFFFF` cards, with **Deep Navy** (`#142B45`) for primary structure and trust, **Emergency Red** (`#D93036`) strictly reserved for SOS actions and active emergency alerts, and **Teal** (`#087F83`) for Carrier Mode participation and peer-to-peer relay status.

## Colors

Brand colors are preserved verbatim alongside accessible container tints and neutral surface tiers derived from the DHOOTA palette.

- **Deep Navy (`deep-navy`, `#142B45`):** Primary brand authority, headers, and high-trust navigation anchors.
- **Emergency Red (`emergency-red`, `#D93036`):** Strictly reserved for SOS triggers, active emergency banners, and critical alerts.
- **Carrier Teal (`carrier-teal`, `#087F83`):** Carrier mode active state, Bluetooth mesh availability, and relay confirmation.
- **App Background (`app-background`, `#F6F8FA`):** Default scaffold background behind elevated white cards.

```yaml
colors:
  deep-navy: "#142B45"
  on-deep-navy: "#FFFFFF"
  emergency-red: "#D93036"
  on-emergency-red: "#FFFFFF"
  carrier-teal: "#087F83"
  on-carrier-teal: "#FFFFFF"
  app-background: "#F6F8FA"
  success: "#137333"
  on-success: "#FFFFFF"
  success-container: "#E6F4EA"
  on-success-container: "#0D5224"
  warning: "#B06000"
  on-warning: "#FFFFFF"
  warning-container: "#FEF3C7"
  on-warning-container: "#5D3200"
  light:
    primary: "#142B45"
    on-primary: "#FFFFFF"
    primary-container: "#D3E4FF"
    on-primary-container: "#031C36"
    secondary: "#087F83"
    on-secondary: "#FFFFFF"
    secondary-container: "#BBFCFF"
    on-secondary-container: "#002021"
    error: "#D93036"
    on-error: "#FFFFFF"
    error-container: "#FFEDEB"
    on-error-container: "#410004"
    surface: "#F6F8FA"
    surface-container-lowest: "#FFFFFF"
    surface-container-low: "#EFF1F3"
    surface-container: "#E0E3E5"
    surface-container-high: "#D3D7DA"
    on-surface: "#142B45"
    on-surface-variant: "#43474D"
    outline: "#74777E"
    outline-variant: "#C4C6CE"
```

## Typography

DHOOTA pairs **Red Hat Display** for clear, authoritative headlines with **Commissioner** for high-legibility body copy and **Reddit Mono** for tabular timestamps, coordinates, and packet counts.

```yaml
typography:
  display-md:
    fontFamily: "Red Hat Display"
    fontSize: 36px
    fontWeight: 700
    lineHeight: 44px
    letterSpacing: -0.5px
  display-md-mobile:
    fontFamily: "Red Hat Display"
    fontSize: 28px
    fontWeight: 700
    lineHeight: 34px
    letterSpacing: -0.25px
  headline-lg:
    fontFamily: "Red Hat Display"
    fontSize: 24px
    fontWeight: 700
    lineHeight: 30px
    letterSpacing: -0.2px
  headline-md:
    fontFamily: "Red Hat Display"
    fontSize: 20px
    fontWeight: 600
    lineHeight: 26px
    letterSpacing: 0px
  title-lg:
    fontFamily: "Commissioner"
    fontSize: 18px
    fontWeight: 600
    lineHeight: 24px
    letterSpacing: 0px
  title-md:
    fontFamily: "Commissioner"
    fontSize: 16px
    fontWeight: 600
    lineHeight: 22px
    letterSpacing: 0px
  body-lg:
    fontFamily: "Commissioner"
    fontSize: 16px
    fontWeight: 400
    lineHeight: 24px
    letterSpacing: 0px
  body-md:
    fontFamily: "Commissioner"
    fontSize: 14px
    fontWeight: 400
    lineHeight: 20px
    letterSpacing: 0px
  label-lg:
    fontFamily: "Commissioner"
    fontSize: 14px
    fontWeight: 600
    lineHeight: 20px
    letterSpacing: 0.1px
  label-md:
    fontFamily: "Commissioner"
    fontSize: 12px
    fontWeight: 600
    lineHeight: 16px
    letterSpacing: 0.2px
  label-sm:
    fontFamily: "Commissioner"
    fontSize: 11px
    fontWeight: 600
    lineHeight: 14px
    letterSpacing: 0.2px
  mono-md:
    fontFamily: "Reddit Mono"
    fontSize: 13px
    fontWeight: 500
    lineHeight: 18px
    letterSpacing: 0px
  mono-sm:
    fontFamily: "Reddit Mono"
    fontSize: 11px
    fontWeight: 500
    lineHeight: 16px
    letterSpacing: 0px
```

## Layout & Spacing

DHOOTA follows an **8-point spacing grid** tailored for native Android mobile viewports (`390px` base width) with generous `16px` horizontal page margins and `48dp+` touch targets on all interactive controls.

```yaml
spacing:
  gutter-xs: 4px
  gutter-sm: 8px
  gutter-md: 16px
  gutter-lg: 24px
  gutter-xl: 32px
  section: 24px
  page-margin: 16px
```

## Elevation & Depth

Hierarchy relies on **tonal surface separation** and **crisp 1px hairline outlines** (`outline-variant`) rather than heavy drop shadows or glassmorphism. Pure white cards (`surface-container-lowest`) sit cleanly over the `#F6F8FA` app background (`surface`). Subtle elevation is reserved only for the primary SOS action trigger and sticky bottom navigation or mode-switch bars.

## Shapes

Cards use **12px to 16px** (`12dp–16dp`) rounded corners to feel approachable yet structured. Primary buttons and mode-switch pills use `full` or `12px` corners, while status chips use `8px` or `full` corners.

```yaml
rounded:
  sm: 8px
  DEFAULT: 12px
  md: 12px
  lg: 16px
  xl: 24px
  full: 9999px
```

## Motion & Micro-interaction

Motion is immediate and purposeful, never decorative. State transitions (such as toggling Carrier Mode on/off or switching between SOS and Carrier modes) settle quickly without distracting animations.

```yaml
motion:
  state-change:
    duration: 120ms
    delay: 0ms
    timingFunction: ease-out
  surface-enter:
    duration: 220ms
    delay: 0ms
    timingFunction: cubic-bezier(0.2, 0, 0, 1)
  surface-exit:
    duration: 150ms
    delay: 0ms
    timingFunction: cubic-bezier(0.3, 0, 1, 1)
```

## Voice & Content Strategy

- **Tone:** Calm, factual, direct, and reassuring. Never alarmist, never robotic, never speculative.
- **Truthful Status Labels:** Only display verified states: *Saved on this phone*, *Waiting for a nearby device*, *Forwarding attempted*, *Received by another device*, *Received by authorised responder*, *Acknowledged by responder*, *Cancelled*, *Expired*, *Delivery not confirmed*. Never claim "Help is on the way" or "Ambulance dispatched" unless genuinely confirmed.
- **Privacy & Restraint:** Carrier screens never show victim names, phone numbers, or private medical details—only encrypted packet IDs, urgency level, distance/hop age, and relay status.
- **Action Labels:** Clear verb-first labels (*Send SOS Alert*, *Enable Carrying*, *Switch to SOS*, *Cancel SOS*).

## Components

Component implementations live as individual HTML sticker sheet files in
`components/`. Each file contains the canonical, styled HTML components with
`<!-- COMPONENT: name -->` comment markers. Read each file before use.

- **Badge** → `@components/badge.html` — `badge-numeric`, `badge-dot`
- **Button** → `@components/button.html` — `button-primary`, `button-icon`, `button-with-icon`
- **Card** → `@components/card.html` — `card-elevated`, `card-action`, `card-interactive`, `card-interactive-2`
- **List** → `@components/list.html` — `list-single`, `list-two-line`, `list-leading-icon`, `list-trailing-action`, `list-interactive`, `list-interactive-2`
- **Toggle** → `@components/toggle.html` — `toggle-standard`, `toggle-label`, `toggle-description`
