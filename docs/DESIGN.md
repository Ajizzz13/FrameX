# FrameX design system

The interface uses a restrained, content first layout: full bleed tiles stacked vertically, one blue accent, a parchment canvas in light mode, and dark tiles with a pure black canvas in dark mode. There are no gradients, glows, decorative grids, or animated pulses.

Source of truth: `app/src/main/java/io/framex/app/ui/Theme.kt` and `Tokens.kt`.

## Color tokens

| Token | Light | Dark | Use |
| --- | --- | --- | --- |
| canvas | `#F5F5F7` | `#000000` | Screen background |
| hero | `#272729` | `#2A2A2C` | Live status tile |
| event | `#252527` | `#272729` | Event log tile and header |
| ink | `#1D1D1F` | `#FFFFFF` | Primary text on light surfaces |
| inkMuted | `#6E6E73` | `#A1A1A6` | Secondary text on light surfaces |
| onDark | `#FFFFFF` | `#FFFFFF` | Primary text on dark tiles |
| onDarkMuted | `#CCCCCC` | `#CCCCCC` | Secondary text on dark tiles |
| card | `#FFFFFF` | `#1D1D1F` | Setup tile surface |
| hairline | `#E0E0E0` | `#3A3A3C` | Dividers inside cards |
| controlBorder | `#86868B` | `#8E8E93` | Outline of unselected chips |
| chipSurface | `#FFFFFF` | `#1D1D1F` | Chip background |
| primary | `#0066CC` | `#2997FF` | Filled buttons and accent text on light cards |
| onPrimary | `#FFFFFF` | `#000000` | Text and icons on filled buttons |
| heroAccent | `#2997FF` | `#2997FF` | Accent text and replay button on dark tiles |
| onHeroAccent | `#000000` | `#000000` | Text and icons on the replay button |
| switchOffTrack | `#86868B` | `#8E8E93` | Off state of switches |
| switchThumbOn | `#FFFFFF` | `#000000` | Thumb of an enabled switch |
| disabledContainer | `#3A3A3C` | `#3A3A3C` | Disabled button fill |
| disabledContent | `#CCCCCC` | `#CCCCCC` | Disabled button label |
| disabledOutline | `#8E8E93` | `#8E8E93` | Disabled outline |
| focusRing | `#0071E3` | `#2997FF` | Keyboard focus indicator |

## Typography

The bundled variable font is Inter. Only four weights are used: 300, 400, 600, and 700.

| Style | Size | Weight | Line height |
| --- | --- | --- | --- |
| heroDisplay | 56 sp | 600 | 60 sp |
| displayLg | 40 sp | 600 | 44 sp |
| displayMd | 34 sp | 600 | 40 sp |
| lead | 28 sp | 400 | 34 sp |
| leadAiry | 24 sp | 300 | 32 sp |
| tagline | 21 sp | 600 | 28 sp |
| bodyStrong | 17 sp | 600 | 24 sp |
| body | 17 sp | 400 | 24 sp |
| caption | 14 sp | 400 | 20 sp |
| captionStrong | 14 sp | 600 | 20 sp |
| buttonLarge | 18 sp | 300 | 24 sp |
| finePrint | 12 sp | 400 | 16 sp |

Timers, bitrate, buffer, and frame counters use tabular numerals so digits do not shift while recording.

## Spacing and shape

- Spacing scale: 4, 8, 12, 17, 24, 32, 48, 80 dp.
- Corner radii: 0, 5, 8, 11, 18 dp, plus the pill radius for buttons and chips.
- Minimum touch target: 48 dp.
- Filled primary actions use the pill shape. Secondary actions on dark tiles use an outlined pill with accent text.
- Options are selectable chips arranged in a wrapping flow. Toggles use platform switches with explicit row labels and state descriptions.

## Contrast verification

Ratios are computed with the WCAG relative luminance formula and rounded to two decimals.

| Foreground | Background | Ratio | Requirement | Result |
| --- | --- | --- | --- | --- |
| `#FFFFFF` | `#0066CC` | 5.57 | 4.5 normal text | Pass |
| `#000000` | `#2997FF` | 6.96 | 4.5 normal text | Pass |
| `#2997FF` | `#272729` | 4.94 | 4.5 normal text | Pass |
| `#2997FF` | `#2A2A2C` | 4.75 | 4.5 normal text | Pass |
| `#2997FF` | `#1D1D1F` | 5.58 | 4.5 normal text | Pass |
| `#2997FF` | `#000000` | 6.96 | 4.5 normal text | Pass |
| `#0066CC` | `#F5F5F7` | 5.11 | 4.5 normal text | Pass |
| `#0066CC` | `#FFFFFF` | 5.57 | 4.5 normal text | Pass |
| `#1D1D1F` | `#F5F5F7` | 15.46 | 4.5 normal text | Pass |
| `#6E6E73` | `#F5F5F7` | 4.66 | 4.5 normal text | Pass |
| `#6E6E73` | `#FFFFFF` | 5.07 | 4.5 normal text | Pass |
| `#FFFFFF` | `#272729` | 14.91 | 4.5 normal text | Pass |
| `#FFFFFF` | `#252527` | 15.30 | 4.5 normal text | Pass |
| `#CCCCCC` | `#272729` | 9.28 | 4.5 normal text | Pass |
| `#CCCCCC` | `#2A2A2C` | 8.92 | 4.5 normal text | Pass |
| `#CCCCCC` | `#252527` | 9.53 | 4.5 normal text | Pass |
| `#CCCCCC` | `#3A3A3C` | 7.07 | 4.5 normal text | Pass |
| `#A1A1A6` | `#000000` | 8.16 | 4.5 normal text | Pass |
| `#A1A1A6` | `#1D1D1F` | 6.54 | 4.5 normal text | Pass |
| `#8E8E93` | `#1D1D1F` | 5.16 | 4.5 normal text | Pass |
| `#8E8E93` | `#000000` | 6.44 | 4.5 normal text | Pass |
| `#8E8E93` | `#2A2A2C` | 4.39 | 3.0 large text and icons | Pass |
| `#86868B` | `#FFFFFF` | 3.62 | 3.0 control boundary | Pass |
| `#86868B` | `#F5F5F7` | 3.33 | 3.0 control boundary | Pass |
| `#0071E3` | `#F5F5F7` | 4.31 | 3.0 focus indicator | Pass |

Muted grey text is never placed on a surface where its ratio falls below 4.5, and `#0066CC` is never used for text on dark surfaces.

## Interaction states

- **Idle**: dark hero tile shows a short headline, the primary Start recording pill, and the current setup summary.
- **Starting**: timer reads `00:00` while the encoder and projection initialize. Controls that change settings are locked.
- **Recording**: timer, live bitrate, frame rate, buffer fill, dropped frames, and encoded size update from native stats. The primary action becomes Stop recording. When instant replay is enabled, Save replay appears as a secondary pill and stays disabled only while a save is in flight.
- **Stopping**: timer freezes while encoders drain and the muxer closes.
- **Error**: an inline card above the setup options explains what failed, uses an assertive live region, and offers a dismiss action. Projection denial guidance appears in the same place.
- **Thermal warning**: a warning badge appears on the hero tile when the thermal status reaches serious or critical, or when the battery temperature reaches 45 degrees Celsius. Recording continues.

## Accessibility

- Every icon only button has a localized content description. The theme pill announces its current mode and the next mode in its click label.
- Buttons expose the Button role, chips expose the RadioButton role within a selectable group, and switches expose a toggleable state with a state description.
- Custom pills, chips, and icon buttons enforce a minimum 48 dp by 48 dp hit area.
- Focus rings use the accent color with a 2 dp outline.
- Text scales with the system font scale. Layouts scroll vertically and wrap option chips instead of clipping.
- Status changes are announced through the live event log and a polite live region on the timer while recording.
