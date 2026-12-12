package com.blurify.lite.render;

import java.util.Arrays;
import java.util.List;

/** Emoji choices. The traced app bundles six sticker PNGs (alien, cool,
 *  ghost, laugh, sad, smiley) drawn over boxes; we draw the matching system
 *  emoji glyphs instead of shipping copied artwork, plus a picker grid. */
public final class Stickers {
    private Stickers() {}

    public static final String SMILEY = "\uD83D\uDE03"; // smiley
    public static final String COOL = "\uD83D\uDE0E";   // cool
    public static final String LAUGH = "\uD83D\uDE02";  // laugh
    public static final String SAD = "\uD83D\uDE22";    // sad
    public static final String GHOST = "\uD83D\uDC7B";  // ghost
    public static final String ALIEN = "\uD83D\uDC7D";  // alien

    public static final List<String> DEFAULTS = Arrays.asList(
            SMILEY, COOL, LAUGH, SAD, GHOST, ALIEN);

    public static final List<String> PICKER = Arrays.asList(
            SMILEY, COOL, LAUGH, SAD, GHOST, ALIEN,
            "\uD83D\uDE00", "\uD83D\uDE09", "\uD83D\uDE0D", "\u263A\uFE0F",
            "\uD83E\uDD29", "\uD83E\uDD2E", "\uD83D\uDE34", "\uD83D\uDE25",
            "\uD83D\uDC4D", "\u2764\uFE0F", "\u2B50", "\uD83D\uDE31",
            "\uD83E\uDD16", "\uD83D\uDC22", "\uD83D\uDC08", "\uD83C\uDF88",
            "\uD83D\uDE45", "\uD83D\uDE4A");
}
