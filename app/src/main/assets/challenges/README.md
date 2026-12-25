# Challenge medals

Original vector artwork, palette derived from ActivityShareImage.kt. Transparent SVG assets with fixed rank numerals converted to paths. No external fonts, scripts or network dependencies.

medals.json maps stable tier IDs to assets. Rank is a visual tier, not a public leaderboard. Challenge definitions must specify explicit achievement thresholds; never infer rank from arbitrary completion percentages. Gold/silver/bronze may represent first/second/third place only where a real ranking exists; otherwise label as achievement tiers. Do not invent competitors.

Render challenge name, sport icon, actual result, target, dates and localized tier label separately using the existing Android Canvas share-poster infrastructure (1080x1350). Do not interpolate untrusted strings into SVG. Android does not natively render arbitrary SVG assets as Drawable: use an audited local renderer or build-time conversion to VectorDrawable/PNG, preserving originals. Validate gradient rendering and small-size contrast before integration. No runtime engine or UI integration in this design-only change.
