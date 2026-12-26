# How Swiss Home looks, moves and talks

Every screen is a poster. One flat colour, one picture that bleeds off an edge, one very large title, and the things you can press. `HomeScreen.kt` is the reference.

## Colour
- `Swiss.Ground` is the paper: clay in the morning, teal in the afternoon, oxblood in the evening, ink blue at night. When a title or app is the subject, the paper takes its colour from the art (`ArtColor`).
- Ink is warm white. Muted ink is for the second line only. Marigold is for progress and "on now", nothing else. `Swiss.Shade` is for strips and panels that lie over any colour.
- No gradients, glows, blurs, scrims, translucent cards or hairline rules. Separate things with space.

## Type
- Anek Latin. `PosterTitle` once per screen. `Heading` for a section only when the contents do not explain themselves. Then `Row`, `Name`, `Text`, `Small`.
- Sentence case everywhere. No capitals for style, no letter-spaced labels.

## Layout
- 1920 x 1080, margins 96 and 56, 12 columns, 24 gutter. Left aligned. Big things near the left, the picture at the right edge.
- Do not repeat the device name, clock, page name or counts at the top of pages. The title says where you are.

## Focus
- Pictures: `pickUp`. The tile lifts on a spring with an ink outline and its row neighbours step aside.
- Words: `inkBlock` / `TextButton` / `ListLine`. An ink block opens out from the left.
- The current choice in a group has a check mark. Focus never moves by itself.

## Motion
- Large areas wipe with a hard edge from the side the key press came from (`Stage`).
- Titles rise word by word (`PosterTitle`). Changing numbers roll (`RollingText`).
- Groups are dealt in, staggered, from below (`dealt`, `staggered`). One arrival per screen.
- Nothing fades just to fade. Nothing loops except to show that the TV is listening or thinking.
- Draw phase only (`graphicsLayer {}`, `drawBehind {}`). The TV has a weak GPU: no blur, no offscreen layers, no full-screen alpha. Respect `LocalReduceMotion`.

## Words
- Say it as you would across a room. Whole phrases: "21 min left on Crunchyroll", not "CONTINUE · CRUNCHYROLL · 21 MIN".
- No middle dots, slashes or dashes as separators, no arrows in text, no "OK opens it" instructions, no key-hint bars. Explain a key only where nobody could guess it (moving an app), and then in one sentence.
- Never name our own plumbing (OMDb, TVmaze, HDMI-CEC, device admin, setup.sh, TCL's app) outside About. Credits that a licence asks for stay in About.
- Errors say what happened and what to do next.
