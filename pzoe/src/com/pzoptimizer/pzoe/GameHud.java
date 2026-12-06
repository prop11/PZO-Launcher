package com.pzoptimizer.pzoe;

import java.util.Map;
import zombie.GameTime;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoPlayer;
import zombie.core.Core;
import zombie.core.textures.NinePatchTexture;
import zombie.core.textures.Texture;
import zombie.iso.weather.ClimateManager;
import zombie.network.GameClient;
import zombie.scripting.objects.MoodleType;
import zombie.ui.Clock;
import zombie.ui.MoodleTextureSet;
import zombie.ui.MoodlesUI;
import zombie.ui.TextManager;
import zombie.ui.UIElement;
import zombie.ui.UIFont;

public final class GameHud {
    // Matches PZOE_UIKit.lua
    private static final double INK_R = 0.90, INK_G = 0.92, INK_B = 0.94;
    private static final double MUTED_R = 0.62, MUTED_G = 0.66, MUTED_B = 0.71;
    private static final float[][] ACCENTS = {
        { 0.36f, 0.60f, 1.00f }, { 0.30f, 0.78f, 0.56f }, { 0.96f, 0.66f, 0.26f },
        { 0.93f, 0.38f, 0.38f }, { 0.67f, 0.52f, 0.98f },
    };
    private static final String CARD = "media/ui/PZOE/np_card.png";
    private static final String FILL = "media/ui/PZOE/np_fill2.png";
    private static final int CARD_PAD = 8, CARD_MIN = 14, FILL_MIN = 6;
    private static final String[] TWO_DIGITS = new String[60];
    private static double accentR = 0.36, accentG = 0.60, accentB = 1.00;
    private static NinePatchTexture card, fill;

    public static volatile boolean enabled;
    private static String timeText, dateText, temperatureText;
    private static int timeKey = -1, dateKey = -1, temperatureKey = Integer.MIN_VALUE;
    private static long nextTemperature;
    private static IsoPlayer temperaturePlayer;

    static {
        for (int i = 0; i < TWO_DIGITS.length; i++) TWO_DIGITS[i] = (i < 10 ? "0" : "") + i;
    }

    private GameHud() {}

    static void setEnabled(boolean value, int accent) {
        float[] a = ACCENTS[accent >= 1 && accent <= ACCENTS.length ? accent - 1 : 0];
        accentR = a[0];
        accentG = a[1];
        accentB = a[2];
        enabled = value;
        if (!value) temperaturePlayer = null;
    }

    public static boolean drawClock(Clock clock, IsoPlayer player, boolean digital, boolean alarm, boolean ringing) {
        if (!clock.isVisible()) return true;
        Core core = Core.getInstance();
        GameTime gameTime = GameTime.getInstance();
        float time = GameClient.client && GameClient.fastForward ? gameTime.serverTimeOfDay : gameTime.getTimeOfDay();
        int hour = (int) time % 24;
        if (hour < 0) hour += 24;
        int minute = Math.max(0, Math.min(5, (int) ((time - (int) time) * 6)));
        boolean twentyFour = core.getOptionClock24Hour();
        int key = hour * 12 + minute * 2 + (twentyFour ? 1 : 0);
        if (timeKey != key) {
            int displayHour = twentyFour ? hour : (hour + 11) % 12 + 1;
            timeText = TWO_DIGITS[displayHour] + ":" + TWO_DIGITS[minute * 10]
                + (twentyFour ? "" : hour < 12 ? " AM" : " PM");
            timeKey = key;
        }

        double width = clock.getWidth();
        double height = clock.getHeight();
        UIFont font = core.getOptionClockSize() == 2 ? UIFont.Medium : UIFont.Small;
        int line = TextManager.instance.getFontHeight(font);
        int smallLine = TextManager.instance.getFontHeight(UIFont.Small);
        boolean details = digital && height >= line + smallLine + 5;
        double y = Math.max(2, (height - line - (details ? smallLine + 1 : 0)) / 2);
        panel(clock, 0, 0, width, height);
        clock.DrawText(font, timeText, 8, y, INK_R, INK_G, INK_B, 1);
        if (alarm || ringing) {
            fill(clock, width - 12, y + (line - 6) / 2.0, 6, 6,
                ringing ? 0.93 : accentR, ringing ? 0.38 : accentG, ringing ? 0.38 : accentB, 1);
        }
        if (details) {
            int day = gameTime.getDay() + 1;
            int month = gameTime.getMonth() + 1;
            boolean monthFirst = core.getOptionClockFormat() == 1;
            int date = (month * 32 + day) * 2 + (monthFirst ? 1 : 0);
            if (dateKey != date) {
                dateText = monthFirst ? TWO_DIGITS[month] + "/" + TWO_DIGITS[day]
                    : TWO_DIGITS[day] + "/" + TWO_DIGITS[month];
                dateKey = date;
            }
            clock.DrawText(UIFont.Small, dateText, 8, y + line + 1, MUTED_R, MUTED_G, MUTED_B, 1);
            if (player != null && width >= 95) {
                boolean celsius = core.getOptionTemperatureDisplayCelsius();
                long now = System.nanoTime();
                if (temperaturePlayer != player || now >= nextTemperature || (temperatureKey & 1) != (celsius ? 1 : 0)) {
                    float air = ClimateManager.getInstance().getAirTemperatureForCharacter(player, false);
                    int degrees = Math.round(celsius ? air : air * 1.8f + 32f);
                    int reading = degrees * 2 + (celsius ? 1 : 0);
                    if (temperatureKey != reading) {
                        temperatureText = degrees + (celsius ? " C" : " F");
                        temperatureKey = reading;
                    }
                    temperaturePlayer = player;
                    nextTemperature = now + 500_000_000L;
                }
                clock.DrawTextRight(UIFont.Small, temperatureText, width - 8, y + line + 1, MUTED_R, MUTED_G, MUTED_B, 1);
            }
        }
        return true;
    }

    public static boolean drawMoodles(MoodlesUI ui, IsoGameCharacter character,
                                      Map<MoodleType, MoodlesUI.MoodleUIData> states,
                                      MoodleTextureSet textures, boolean mouseOver, int hovered) {
        Core core = Core.getInstance();
        if (core.getBlinkingMoodle() != null) return false;
        double size = ui.getWidth();
        int slot = 0;
        for (var entry : states.entrySet()) {
            MoodlesUI.MoodleUIData state = entry.getValue();
            if (state.slotsPos >= 10000f) continue;
            int y = (int) state.slotsPos;
            boolean highlighted = mouseOver && hovered == slot++;
            if (ui.getAbsoluteY() + y > core.getScreenHeight()) continue;
            panel(ui, 0, y, size, size);
            var color = state.goodBadNeutral == 1 ? core.getGoodHighlitedColor() : core.getBadHighlitedColor();
            double r = state.goodBadNeutral == 0 ? accentR : color.getR();
            double g = state.goodBadNeutral == 0 ? accentG : color.getG();
            double b = state.goodBadNeutral == 0 ? accentB : color.getB();
            int level = Math.max(0, Math.min(4, state.level));
            if (level > 0) {
                // Level as four pips along the bottom, lit up to the moodle's level
                double pad = Math.max(3, size / 9);
                double gap = 2;
                double pip = (size - pad * 2 - gap * 3) / 4;
                double py = y + size - pad - 3;
                for (int i = 0; i < 4; i++) {
                    boolean lit = i < level;
                    fill(ui, pad + i * (pip + gap), py, pip, 3, lit ? r : 0.25, lit ? g : 0.27, lit ? b : 0.31, lit ? 1 : 0.8);
                }
            }
            Texture icon = textures.getTexture(entry.getKey());
            if (icon != null) {
                double pad = Math.max(2, size / 7);
                ui.DrawTextureScaledCol(icon, pad, y + pad - 1, size - pad * 2, size - pad * 2, 1, 1, 1, 1);
            }
            if (highlighted) {
                String title = character.getMoodles().getMoodleDisplayString(entry.getKey());
                String description = character.getMoodles().getMoodleDescriptionString(entry.getKey());
                TextManager text = TextManager.instance;
                int line = text.getFontHeight(UIFont.Small);
                int width = Math.max(text.MeasureStringX(UIFont.Small, title), text.MeasureStringX(UIFont.Small, description));
                panel(ui, -width - 30, y, width + 20, line * 2 + 12);
                fill(ui, -width - 30 + 6, y + 6, 2, line * 2, r, g, b, 1);
                ui.DrawText(UIFont.Small, title, -width - 18, y + 5, INK_R, INK_G, INK_B, 1);
                ui.DrawText(UIFont.Small, description, -width - 18, y + line + 6, MUTED_R, MUTED_G, MUTED_B, 1);
            }
        }
        return true;
    }

    // Nine-patches load as async assets: null until ready, then cached
    private static NinePatchTexture patch(String path, boolean isCard) {
        NinePatchTexture t = isCard ? card : fill;
        if (t != null) return t;
        t = NinePatchTexture.getSharedTexture(path);
        if (t == null || !t.isReady()) return null;
        if (isCard) card = t; else fill = t;
        return t;
    }

    private static void panel(UIElement ui, double x, double y, double w, double h) {
        NinePatchTexture t = w >= CARD_MIN && h >= CARD_MIN ? patch(CARD, true) : null;
        if (t == null) {
            ui.DrawTextureScaledCol(null, x, y, w, h, 0.078, 0.090, 0.110, 0.965);
            return;
        }
        float ax = (float) Math.floor(ui.getAbsoluteX() + x) - CARD_PAD;
        float ay = (float) Math.floor(ui.getAbsoluteY() + y) - CARD_PAD;
        t.render(ax, ay, (float) Math.floor(w) + CARD_PAD * 2, (float) Math.floor(h) + CARD_PAD * 2, 1, 1, 1, 1);
    }

    private static void fill(UIElement ui, double x, double y, double w, double h, double r, double g, double b, double a) {
        NinePatchTexture t = w >= FILL_MIN && h >= FILL_MIN ? patch(FILL, false) : null;
        if (t == null) {
            ui.DrawTextureScaledCol(null, x, y, w, h, r, g, b, a);
            return;
        }
        t.render((float) Math.floor(ui.getAbsoluteX() + x), (float) Math.floor(ui.getAbsoluteY() + y),
            (float) Math.floor(w), (float) Math.floor(h), (float) r, (float) g, (float) b, (float) a);
    }
}
