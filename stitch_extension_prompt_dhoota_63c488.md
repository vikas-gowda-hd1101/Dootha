# DHOOTA — Stitch Frontend Completion Prompt
## Extend the existing SOS Home + Carrier Home designs. Do not redesign from scratch.

Act as a senior Android product designer and UX architect. Extend the existing DHOOTA Stitch project using the supplied SOS Home and Carrier Home HTML exports as visual references.

This is a continuation of the existing design, not a new product concept. Preserve its established visual language:
- Deep navy `#142B45`
- Emergency red `#D93036`
- Carrier teal `#087F83`
- Light background `#F6F8FA`
- White surfaces and restrained neutral borders
- Red Hat Display headings, Commissioner body text, Reddit Mono only for technical identifiers / coordinates
- 8-point spacing rhythm, 12–16px card radii, compact native-mobile layouts, clear focus and touch states

The current exports contain only two screens:
1. `SOS Home` (`sos-home/SOSHome.html`)
2. `Carrier Home` (`carrier-home/CarrierHome.html`)

The SOS Home currently links to missing SOS Review and Active SOS pages. The Carrier Home links back to SOS Home. Complete the missing journeys and ensure every link in the final prototype resolves to an actual screen.

## Product rules

DHOOTA One is one Android application with two modes:
- SOS mode for a person requesting help or a bystander reporting an emergency.
- Carrier mode for a participating community member who stores and forwards eligible emergency envelopes.

A carrier can also be a victim. SOS must always remain accessible from Carrier Mode. A guest must be able to request help without creating an account or completing a profile.

Healthcare endpoints (doctors, nurses, ASHA Karyakartes and hospital personnel) belong to the separate future application, DHOOTA Care. Do not add their professional dashboards or imply that registering as a DHOOTA One carrier grants healthcare privileges.

An account is for profile and carrier participation. Registration/sign-in must not block guest SOS. Carrier activation must be explicit and consent-based; do not silently start background scanning immediately after login.

## Screens to retain and improve

### 1. SOS Home — `sos-home/SOSHome.html`
Keep the emergency-first layout and large red SOS action. Keep “Someone Else Needs Help?” as the secondary action. Keep My Alerts and a lower “Help your community / Become a Carrier” entry.

Correct the following:
- Remove the hard-coded GPS coordinates `18.5204° N, 73.8567° E`.
- Show a live UI state only when actual location state is provided. Otherwise show “Location unavailable” or “Location permission not granted”.
- Replace the assertion “Bluetooth mesh ready” with separate factual states: Bluetooth on/off, permission granted/not granted, nearby participating devices found/not found. Never imply relay readiness just because Bluetooth is on.
- SOS must not require login, name, address, medical details or internet.
- Do not show a fake map pin or fabricated current location.

### 2. Carrier Home — `carrier-home/CarrierHome.html`
Preserve the Rapido-Captain-inspired carrying ON/OFF control, but keep it distinctly DHOOTA.

Correct the demo/static values:
- Remove invented “2 Packets”, “1 discovered”, `-64 dBm`, “~18m”, packet IDs and timestamps unless explicitly labelled as example data.
- Do not estimate physical distance from RSSI.
- Use empty states such as “No nearby participating devices found” and “No alerts stored yet”.
- “Stored locally” must mean the message is durably saved on this device, not simply received in memory.
- Only show “Stored by another device” after a genuine application-level custody acknowledgement.
- Keep a persistent, obvious “I NEED HELP” action in Carrier Mode.
- Show carrying consent, battery/background explanation and a visible OFF state.

## Required new screens and exact export paths

Create these as separate, mobile-sized screens. Use the paths and filenames as the screen/page names in the export where possible:

### A. SOS and bystander journeys
1. `sos-review/SOSReview.html` — review and confirmation for a self SOS. Include emergency category, location source/freshness and a clear confirm action. Do not force a long form.
2. `bystander-report/BystanderReport.html` — report an emergency for someone else. Include emergency category, affected-person identity known/unknown, approximate number of people affected, optional description and location availability. Keep reporter separate from affected person.
3. `active-sos/ActiveSOS.html` — active SOS status with event timeline, cancel action and honest delivery states.
4. `my-alerts/MyAlerts.html` — list of SOS reports created by this user, active/cancelled/expired status, empty state.
5. `alert-detail/AlertDetail.html` — details and event history for one locally known alert.
6. `cancel-sos/CancelSOS.html` — cancellation confirmation, explain that cancellation must propagate when devices reconnect.

### B. Account and profile (never blocks guest SOS)
7. `account/SignIn.html` — email/password, show/hide password, forgot password, create account, continue as guest.
8. `account/CreateAccount.html` — name, email, mobile number, password and confirmation; concise validation states.
9. `account/ForgotPassword.html` — reset request and offline/unavailable state. Do not claim an email was sent in a frontend prototype.
10. `profile/PersonalProfile.html` — name, preferred name, phone, email, optional residential address. Address is private by default.
11. `profile/MedicalProfile.html` — optional blood group, allergies, current medications, medical conditions, important medical notes and optional prescription/document attachment. Mark details “Self-reported — not verified”. Every field is optional and user-controlled. Do not send this full profile to carriers.
12. `profile/EmergencyContacts.html` — one or more trusted contacts with clear sharing controls.
13. `profile/PrivacySharing.html` — preview and controls for basic emergency details, location, medical information and emergency contacts. Make it clear that carrier devices do not see private medical data.

### C. Carrier onboarding and operations
14. `carrier-onboarding/CarrierOnboarding.html` — explain what the phone does as a carrier, what it stores, data visibility, battery/background behaviour and how to opt in.
15. `carrier-permissions/CarrierPermissions.html` — explain Bluetooth/Nearby and notification permissions in plain language, with granted/denied/settings states. Do not imply permissions guarantee delivery.
16. `carrier-incoming/CarrierIncomingAlert.html` — generic, privacy-preserving alert received. Show only an anonymous reference, emergency category if permitted, age/expiry and generalised location only if policy allows. No victim name, phone or medical history.
17. `carrier-queue/CarrierQueue.html` — pending, attempted, custody-confirmed, expired and failed-to-forward message groups.
18. `carrier-activity/CarrierActivity.html` — actual transfer event history. Distinguish attempted transfer from recipient custody acknowledgement.
19. `carrier-network/CarrierNetworkStatus.html` — Bluetooth state, permissions, discovery state, connected peers only when genuinely connected, service state and error explanations.

### D. Accessibility and communication support
20. `accessibility/AccessibilityHub.html` — a first-class entry reachable from SOS Home and Settings, not buried several screens deep.
21. `accessibility/VisualAccessibility.html` — normal/high/extra-high contrast, text-size choices, reduce motion, large controls, clear icon labels and a preview.
22. `accessibility/CommunicationSupport.html` — “I have difficulty speaking”, text-first communication, type-to-communicate, quick phrase cards and optional text-to-speech. Do not require voice input.
23. `accessibility/ISLEmergencyPhrases.html` — offline Indian Sign Language emergency phrase library with large phrase cards, text/captions and a prominent video-demonstration area. Use placeholders marked “ISL video asset to be supplied”; do not invent sign-language video or claim AI translation.
24. `accessibility/HearingSupport.html` — visual alerts, vibration preferences, captions and text-first instructions.
25. `accessibility/ShortcutSetup.html` — explain how a supported device shortcut may launch DHOOTA SOS, include a test action and accidental-trigger/cancel guidance. Do not claim every Android phone allows a third-party app to intercept the power key.

### E. Settings and shared states
26. `settings/Settings.html` — profile, privacy, accessibility, carrier participation, notifications and app information.
27. Provide reusable visual states: loading, offline, no location, no Bluetooth, permission denied, no nearby devices, no alerts, transfer pending, transfer failed, stored by peer, alert expired and cancellation pending.

## Emergency status language — mandatory

Use these distinct states and never conflate them:
- Saved on this phone
- Queued for forwarding
- Transfer attempted
- Received by a nearby app
- Stored by nearby device (only after custody ACK)
- Received by healthcare responder
- Acknowledged by healthcare responder
- Assistance accepted
- Resolution reported
- Cancelled / cancellation pending
- Expired
- Delivery not confirmed

A carrier receipt is not a healthcare responder acknowledgement. A responder acknowledgement is not proof of physical arrival. Do not write “Help is on the way”, “Hospital notified” or “Ambulance dispatched” unless an actual verified external integration confirms that event.

## Accessibility content rules

- ISL means Indian Sign Language; design an offline phrasebook, not a fake real-time translator.
- ISL content must ultimately use authentic, reviewed and appropriately licensed sign assets. Mark missing media as placeholders.
- A phrase should have a stable phrase ID and visible text equivalent so the later message protocol can transmit the small ID/text rather than video.
- Speech-disability support must work without microphone or voice recognition.
- Optional text-to-speech is an aid, not a required interaction.
- Support screen readers, visible focus, scalable text and non-colour status indicators.

## Prototype journeys — connect all screens

Journey 1: App opens → SOS Home → Self SOS Review → Confirm → Active SOS → My Alerts.
Journey 2: SOS Home → Someone Else Needs Help → Bystander Report → Review → Confirm → Active SOS.
Journey 3: SOS Home → Become a Carrier → Sign In/Create Account → Carrier Onboarding → Permission explanation → Carrier Home.
Journey 4: Carrier Home → Incoming Alert → Privacy-preserving alert details → Store/Forward → Carrier Queue → Activity.
Journey 5: Carrier Home → persistent I NEED HELP action → Self SOS Review → Active SOS.
Journey 6: SOS Home → Accessibility → ISL phrase library → phrase demonstration placeholder.
Journey 7: SOS Home → Accessibility → Communication Support → type message/choose phrase → display communication card.
Journey 8: SOS Home → Sign In/Create Account → Personal Profile → Optional Medical Profile → Emergency Contacts → Privacy Sharing.

Every button and link must navigate to an existing screen or perform an obvious prototype interaction. No dead links, no invented pages referenced without an export.

## Visual quality constraints

Preserve the existing design quality. Avoid generic AI-app patterns:
- no random gradients, glassmorphism, decorative blobs or meaningless dashboards
- no invented metrics, distances, coordinates, packet counts or status timestamps
- no emoji as primary icons
- avoid putting every element into a separate card
- use deliberate whitespace and consistent typography
- adapt for 360–430dp phone widths and system font scaling
- account for status bar, navigation bar and on-screen keyboard
- maintain accessible contrast and large touch targets

## Export requirements

Export the completed screen set as separate files in a consistent folder structure matching the paths above. Include:
- all HTML/screens
- a screen index or README describing the navigation graph
- shared design tokens/components where the export format supports them
- all assets used, with licensing/source notes for any ISL media
- no broken relative links

The HTML export is a DESIGN REFERENCE for the Google AI Studio implementation. It is not the production Android app. Do not rely on Tailwind CDN, Google Fonts CDN or internet-hosted assets at runtime. The implementation will be native Android/Kotlin/Jetpack Compose and must work offline.

Do not invent backend functionality. All prototype data must be clearly identified as sample data.
