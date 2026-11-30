# PulseLibre FIT Sport-Icons

83 original PulseLibre outline SVGs (24×24, tint via currentColor), based on the numeric Sport enum in [Garmin FIT SDK 21.222.0](https://github.com/garmin/fit-java-sdk/blob/main/src/main/java/com/garmin/fit/Sport.java). The SVG artwork is independent and does not ship Garmin SDK code. SubSport intentionally out of scope.

Codes 254 ALL and 255 INVALID have reference/fallback icons but are not selectable sports. GENERIC 0 is the general fallback; retain raw unknown or unsupported IDs and allow manual assignment. Do not claim every FIT sport is recorded by CIRQA. Use localized display names, never enum names as UI copy. Existing manual choices must survive migration. Convert SVGs to Android vector drawables as appropriate, test 24dp, dark/light, and contrast.

[Icon overview](preview.svg)

| FIT ID | Enum | German design label | SVG |
|---:|---|---|---|
| 0 | GENERIC | Allgemein | [SVG](000-generic.svg) |
| 1 | RUNNING | Laufen | [SVG](001-running.svg) |
| 2 | CYCLING | Radfahren | [SVG](002-cycling.svg) |
| 3 | TRANSITION | Wechselzone | [SVG](003-transition.svg) |
| 4 | FITNESS_EQUIPMENT | Fitnessgeräte | [SVG](004-fitness-equipment.svg) |
| 5 | SWIMMING | Schwimmen | [SVG](005-swimming.svg) |
| 6 | BASKETBALL | Basketball | [SVG](006-basketball.svg) |
| 7 | SOCCER | Fußball | [SVG](007-soccer.svg) |
| 8 | TENNIS | Tennis | [SVG](008-tennis.svg) |
| 9 | AMERICAN_FOOTBALL | American Football | [SVG](009-american-football.svg) |
| 10 | TRAINING | Training | [SVG](010-training.svg) |
| 11 | WALKING | Gehen | [SVG](011-walking.svg) |
| 12 | CROSS_COUNTRY_SKIING | Skilanglauf | [SVG](012-cross-country-skiing.svg) |
| 13 | ALPINE_SKIING | Ski alpin | [SVG](013-alpine-skiing.svg) |
| 14 | SNOWBOARDING | Snowboard | [SVG](014-snowboarding.svg) |
| 15 | ROWING | Rudern | [SVG](015-rowing.svg) |
| 16 | MOUNTAINEERING | Bergsteigen | [SVG](016-mountaineering.svg) |
| 17 | HIKING | Wandern | [SVG](017-hiking.svg) |
| 18 | MULTISPORT | Multisport | [SVG](018-multisport.svg) |
| 19 | PADDLING | Paddeln | [SVG](019-paddling.svg) |
| 20 | FLYING | Fliegen | [SVG](020-flying.svg) |
| 21 | E_BIKING | E-Bike | [SVG](021-e-biking.svg) |
| 22 | MOTORCYCLING | Motorrad | [SVG](022-motorcycling.svg) |
| 23 | BOATING | Bootfahren | [SVG](023-boating.svg) |
| 24 | DRIVING | Autofahren | [SVG](024-driving.svg) |
| 25 | GOLF | Golf | [SVG](025-golf.svg) |
| 26 | HANG_GLIDING | Drachenfliegen | [SVG](026-hang-gliding.svg) |
| 27 | HORSEBACK_RIDING | Reiten | [SVG](027-horseback-riding.svg) |
| 28 | HUNTING | Jagd | [SVG](028-hunting.svg) |
| 29 | FISHING | Angeln | [SVG](029-fishing.svg) |
| 30 | INLINE_SKATING | Inline-Skating | [SVG](030-inline-skating.svg) |
| 31 | ROCK_CLIMBING | Klettern | [SVG](031-rock-climbing.svg) |
| 32 | SAILING | Segeln | [SVG](032-sailing.svg) |
| 33 | ICE_SKATING | Eislaufen | [SVG](033-ice-skating.svg) |
| 34 | SKY_DIVING | Fallschirmspringen | [SVG](034-sky-diving.svg) |
| 35 | SNOWSHOEING | Schneeschuhwandern | [SVG](035-snowshoeing.svg) |
| 36 | SNOWMOBILING | Schneemobil | [SVG](036-snowmobiling.svg) |
| 37 | STAND_UP_PADDLEBOARDING | Stand-up-Paddling | [SVG](037-stand-up-paddleboarding.svg) |
| 38 | SURFING | Surfen | [SVG](038-surfing.svg) |
| 39 | WAKEBOARDING | Wakeboard | [SVG](039-wakeboarding.svg) |
| 40 | WATER_SKIING | Wasserski | [SVG](040-water-skiing.svg) |
| 41 | KAYAKING | Kajak | [SVG](041-kayaking.svg) |
| 42 | RAFTING | Rafting | [SVG](042-rafting.svg) |
| 43 | WINDSURFING | Windsurfen | [SVG](043-windsurfing.svg) |
| 44 | KITESURFING | Kitesurfen | [SVG](044-kitesurfing.svg) |
| 45 | TACTICAL | Taktiktraining | [SVG](045-tactical.svg) |
| 46 | JUMPMASTER | Fallschirmtraining | [SVG](046-jumpmaster.svg) |
| 47 | BOXING | Boxen | [SVG](047-boxing.svg) |
| 48 | FLOOR_CLIMBING | Treppensteigen | [SVG](048-floor-climbing.svg) |
| 49 | BASEBALL | Baseball | [SVG](049-baseball.svg) |
| 53 | DIVING | Tauchen | [SVG](053-diving.svg) |
| 56 | SHOOTING | Schießsport | [SVG](056-shooting.svg) |
| 58 | WINTER_SPORT | Wintersport | [SVG](058-winter-sport.svg) |
| 59 | GRINDING | Grinder-Training | [SVG](059-grinding.svg) |
| 62 | HIIT | HIIT | [SVG](062-hiit.svg) |
| 63 | VIDEO_GAMING | Gaming | [SVG](063-video-gaming.svg) |
| 64 | RACKET | Schlägersport | [SVG](064-racket.svg) |
| 65 | WHEELCHAIR_PUSH_WALK | Rollstuhl – Gehen | [SVG](065-wheelchair-push-walk.svg) |
| 66 | WHEELCHAIR_PUSH_RUN | Rollstuhl – Rennen | [SVG](066-wheelchair-push-run.svg) |
| 67 | MEDITATION | Meditation | [SVG](067-meditation.svg) |
| 68 | PARA_SPORT | Parasport | [SVG](068-para-sport.svg) |
| 69 | DISC_GOLF | Disc Golf | [SVG](069-disc-golf.svg) |
| 70 | TEAM_SPORT | Mannschaftssport | [SVG](070-team-sport.svg) |
| 71 | CRICKET | Cricket | [SVG](071-cricket.svg) |
| 72 | RUGBY | Rugby | [SVG](072-rugby.svg) |
| 73 | HOCKEY | Hockey | [SVG](073-hockey.svg) |
| 74 | LACROSSE | Lacrosse | [SVG](074-lacrosse.svg) |
| 75 | VOLLEYBALL | Volleyball | [SVG](075-volleyball.svg) |
| 76 | WATER_TUBING | Reifenziehen | [SVG](076-water-tubing.svg) |
| 77 | WAKESURFING | Wakesurfen | [SVG](077-wakesurfing.svg) |
| 78 | WATER_SPORT | Wassersport | [SVG](078-water-sport.svg) |
| 79 | ARCHERY | Bogenschießen | [SVG](079-archery.svg) |
| 80 | MIXED_MARTIAL_ARTS | Mixed Martial Arts | [SVG](080-mixed-martial-arts.svg) |
| 81 | MOTOR_SPORTS | Motorsport | [SVG](081-motor-sports.svg) |
| 82 | SNORKELING | Schnorcheln | [SVG](082-snorkeling.svg) |
| 83 | DANCE | Tanzen | [SVG](083-dance.svg) |
| 84 | JUMP_ROPE | Seilspringen | [SVG](084-jump-rope.svg) |
| 85 | POOL_APNEA | Apnoetauchen im Pool | [SVG](085-pool-apnea.svg) |
| 86 | MOBILITY | Mobilität | [SVG](086-mobility.svg) |
| 87 | GEOCACHING | Geocaching | [SVG](087-geocaching.svg) |
| 88 | CANOEING | Kanufahren | [SVG](088-canoeing.svg) |
| 254 | ALL | Alle (Sondercode) | [SVG](254-all.svg) |
| 255 | INVALID | Ungültig (Sondercode) | [SVG](255-invalid.svg) |
