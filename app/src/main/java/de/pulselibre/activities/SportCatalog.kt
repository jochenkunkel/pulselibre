package de.pulselibre.activities

import android.content.Context
import de.pulselibre.R

/**
 * #812: the complete FIT `sport` enum (Garmin FIT profile 21.222.0, 83 values) with localized names and the PulseLibre
 * outline icons (design/activity-icons/fit-sport). The sport ID is the stable identity; unknown future codes are kept and
 * shown as "general". 254 ALL / 255 INVALID are technical codes: they have icons but cannot be picked.
 * This is the FIT catalog – not a claim that the CIRQA band records every sport.
 * Generated table (tools/svg_to_vector_sport_icons.py for the icons); keep IDs in sync with the design README.
 */
object SportCatalog {
    data class Sport(val id: Int, val enumName: String, val label: Int, val icon: Int) {
        val selectable get() = id != ALL && id != INVALID
    }
    const val GENERIC = 0
    const val ALL = 254
    const val INVALID = 255

    val ALL_SPORTS: List<Sport> = listOf(
        Sport(0, "GENERIC", R.string.sport_000, R.drawable.ic_sport_000),
        Sport(1, "RUNNING", R.string.sport_001, R.drawable.ic_sport_001),
        Sport(2, "CYCLING", R.string.sport_002, R.drawable.ic_sport_002),
        Sport(3, "TRANSITION", R.string.sport_003, R.drawable.ic_sport_003),
        Sport(4, "FITNESS_EQUIPMENT", R.string.sport_004, R.drawable.ic_sport_004),
        Sport(5, "SWIMMING", R.string.sport_005, R.drawable.ic_sport_005),
        Sport(6, "BASKETBALL", R.string.sport_006, R.drawable.ic_sport_006),
        Sport(7, "SOCCER", R.string.sport_007, R.drawable.ic_sport_007),
        Sport(8, "TENNIS", R.string.sport_008, R.drawable.ic_sport_008),
        Sport(9, "AMERICAN_FOOTBALL", R.string.sport_009, R.drawable.ic_sport_009),
        Sport(10, "TRAINING", R.string.sport_010, R.drawable.ic_sport_010),
        Sport(11, "WALKING", R.string.sport_011, R.drawable.ic_sport_011),
        Sport(12, "CROSS_COUNTRY_SKIING", R.string.sport_012, R.drawable.ic_sport_012),
        Sport(13, "ALPINE_SKIING", R.string.sport_013, R.drawable.ic_sport_013),
        Sport(14, "SNOWBOARDING", R.string.sport_014, R.drawable.ic_sport_014),
        Sport(15, "ROWING", R.string.sport_015, R.drawable.ic_sport_015),
        Sport(16, "MOUNTAINEERING", R.string.sport_016, R.drawable.ic_sport_016),
        Sport(17, "HIKING", R.string.sport_017, R.drawable.ic_sport_017),
        Sport(18, "MULTISPORT", R.string.sport_018, R.drawable.ic_sport_018),
        Sport(19, "PADDLING", R.string.sport_019, R.drawable.ic_sport_019),
        Sport(20, "FLYING", R.string.sport_020, R.drawable.ic_sport_020),
        Sport(21, "E_BIKING", R.string.sport_021, R.drawable.ic_sport_021),
        Sport(22, "MOTORCYCLING", R.string.sport_022, R.drawable.ic_sport_022),
        Sport(23, "BOATING", R.string.sport_023, R.drawable.ic_sport_023),
        Sport(24, "DRIVING", R.string.sport_024, R.drawable.ic_sport_024),
        Sport(25, "GOLF", R.string.sport_025, R.drawable.ic_sport_025),
        Sport(26, "HANG_GLIDING", R.string.sport_026, R.drawable.ic_sport_026),
        Sport(27, "HORSEBACK_RIDING", R.string.sport_027, R.drawable.ic_sport_027),
        Sport(28, "HUNTING", R.string.sport_028, R.drawable.ic_sport_028),
        Sport(29, "FISHING", R.string.sport_029, R.drawable.ic_sport_029),
        Sport(30, "INLINE_SKATING", R.string.sport_030, R.drawable.ic_sport_030),
        Sport(31, "ROCK_CLIMBING", R.string.sport_031, R.drawable.ic_sport_031),
        Sport(32, "SAILING", R.string.sport_032, R.drawable.ic_sport_032),
        Sport(33, "ICE_SKATING", R.string.sport_033, R.drawable.ic_sport_033),
        Sport(34, "SKY_DIVING", R.string.sport_034, R.drawable.ic_sport_034),
        Sport(35, "SNOWSHOEING", R.string.sport_035, R.drawable.ic_sport_035),
        Sport(36, "SNOWMOBILING", R.string.sport_036, R.drawable.ic_sport_036),
        Sport(37, "STAND_UP_PADDLEBOARDING", R.string.sport_037, R.drawable.ic_sport_037),
        Sport(38, "SURFING", R.string.sport_038, R.drawable.ic_sport_038),
        Sport(39, "WAKEBOARDING", R.string.sport_039, R.drawable.ic_sport_039),
        Sport(40, "WATER_SKIING", R.string.sport_040, R.drawable.ic_sport_040),
        Sport(41, "KAYAKING", R.string.sport_041, R.drawable.ic_sport_041),
        Sport(42, "RAFTING", R.string.sport_042, R.drawable.ic_sport_042),
        Sport(43, "WINDSURFING", R.string.sport_043, R.drawable.ic_sport_043),
        Sport(44, "KITESURFING", R.string.sport_044, R.drawable.ic_sport_044),
        Sport(45, "TACTICAL", R.string.sport_045, R.drawable.ic_sport_045),
        Sport(46, "JUMPMASTER", R.string.sport_046, R.drawable.ic_sport_046),
        Sport(47, "BOXING", R.string.sport_047, R.drawable.ic_sport_047),
        Sport(48, "FLOOR_CLIMBING", R.string.sport_048, R.drawable.ic_sport_048),
        Sport(49, "BASEBALL", R.string.sport_049, R.drawable.ic_sport_049),
        Sport(53, "DIVING", R.string.sport_053, R.drawable.ic_sport_053),
        Sport(56, "SHOOTING", R.string.sport_056, R.drawable.ic_sport_056),
        Sport(58, "WINTER_SPORT", R.string.sport_058, R.drawable.ic_sport_058),
        Sport(59, "GRINDING", R.string.sport_059, R.drawable.ic_sport_059),
        Sport(62, "HIIT", R.string.sport_062, R.drawable.ic_sport_062),
        Sport(63, "VIDEO_GAMING", R.string.sport_063, R.drawable.ic_sport_063),
        Sport(64, "RACKET", R.string.sport_064, R.drawable.ic_sport_064),
        Sport(65, "WHEELCHAIR_PUSH_WALK", R.string.sport_065, R.drawable.ic_sport_065),
        Sport(66, "WHEELCHAIR_PUSH_RUN", R.string.sport_066, R.drawable.ic_sport_066),
        Sport(67, "MEDITATION", R.string.sport_067, R.drawable.ic_sport_067),
        Sport(68, "PARA_SPORT", R.string.sport_068, R.drawable.ic_sport_068),
        Sport(69, "DISC_GOLF", R.string.sport_069, R.drawable.ic_sport_069),
        Sport(70, "TEAM_SPORT", R.string.sport_070, R.drawable.ic_sport_070),
        Sport(71, "CRICKET", R.string.sport_071, R.drawable.ic_sport_071),
        Sport(72, "RUGBY", R.string.sport_072, R.drawable.ic_sport_072),
        Sport(73, "HOCKEY", R.string.sport_073, R.drawable.ic_sport_073),
        Sport(74, "LACROSSE", R.string.sport_074, R.drawable.ic_sport_074),
        Sport(75, "VOLLEYBALL", R.string.sport_075, R.drawable.ic_sport_075),
        Sport(76, "WATER_TUBING", R.string.sport_076, R.drawable.ic_sport_076),
        Sport(77, "WAKESURFING", R.string.sport_077, R.drawable.ic_sport_077),
        Sport(78, "WATER_SPORT", R.string.sport_078, R.drawable.ic_sport_078),
        Sport(79, "ARCHERY", R.string.sport_079, R.drawable.ic_sport_079),
        Sport(80, "MIXED_MARTIAL_ARTS", R.string.sport_080, R.drawable.ic_sport_080),
        Sport(81, "MOTOR_SPORTS", R.string.sport_081, R.drawable.ic_sport_081),
        Sport(82, "SNORKELING", R.string.sport_082, R.drawable.ic_sport_082),
        Sport(83, "DANCE", R.string.sport_083, R.drawable.ic_sport_083),
        Sport(84, "JUMP_ROPE", R.string.sport_084, R.drawable.ic_sport_084),
        Sport(85, "POOL_APNEA", R.string.sport_085, R.drawable.ic_sport_085),
        Sport(86, "MOBILITY", R.string.sport_086, R.drawable.ic_sport_086),
        Sport(87, "GEOCACHING", R.string.sport_087, R.drawable.ic_sport_087),
        Sport(88, "CANOEING", R.string.sport_088, R.drawable.ic_sport_088),
        Sport(254, "ALL", R.string.sport_254, R.drawable.ic_sport_254),
        Sport(255, "INVALID", R.string.sport_255, R.drawable.ic_sport_255),
    )
    private val byId = ALL_SPORTS.associateBy { it.id }

    /** Known sport, or null for codes outside the catalog (the raw code is kept by the caller). */
    fun of(id: Int?): Sport? = id?.let { byId[it] }

    fun label(context: Context, id: Int): String = of(id)?.let { context.getString(it.label) } ?: context.getString(R.string.sport_unknown_code, id)
    fun icon(id: Int?): Int = of(id)?.icon ?: R.drawable.ic_sport_000

    /** Selectable sports sorted by their name in the app language. */
    fun selectable(context: Context): List<Sport> {
        val collator = java.text.Collator.getInstance(context.resources.configuration.locales[0])
        return ALL_SPORTS.filter { it.selectable }.sortedWith { a, b -> collator.compare(context.getString(a.label), context.getString(b.label)) }
    }
}
