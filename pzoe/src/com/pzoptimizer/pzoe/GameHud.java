package com.pzoptimizer.pzoe;

import java.util.Map;
import zombie.GameTime;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoPlayer;
import zombie.core.Core;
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
    private static final double INK_R = 0.92, INK_G = 0.95, INK_B = 0.94;
    private static final double ACCENT_R = 0.63, ACCENT_G = 0.88, ACCENT_B = 0.76;
    private static final String[] TWO_DIGITS = new String[60];

    public static volatile boolean enabled;
    private static String timeText, dateText, temperatureText;
    private static int timeKey = -1, dateKey = -1, temperatureKey = Integer.MIN_VALUE;
    private static long nextTemperature;
    private static IsoPlayer temperaturePlayer;

    static {
        for (int i = 0; i < TWO_DIGITS.length; i++) TWO_DIGITS[i] = (i < 10 ? "0" : "") + i;
    }

    private GameHud() {}

    static void setEnabled(boolean value) {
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
        clock.DrawTextureScaledCol(null, 0, 0, width, 2, ACCENT_R, ACCENT_G, ACCENT_B, 1);
        clock.DrawText(font, timeText, 6, y, INK_R, INK_G, INK_B, 1);
        if (alarm || ringing) {
            clock.DrawTextureScaledCol(null, width - 9, y + (line - 6) / 2.0, 5, 5,
                ringing ? 1 : ACCENT_R, ringing ? 0.42 : ACCENT_G, ringing ? 0.32 : ACCENT_B, 1);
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
            clock.DrawText(UIFont.Small, dateText, 6, y + line + 1, 0.73, 0.80, 0.81, 1);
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
                clock.DrawTextRight(UIFont.Small, temperatureText, width - 6, y + line + 1, 0.73, 0.80, 0.81, 1);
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
            double r = state.goodBadNeutral == 0 ? ACCENT_R : color.getR();
            double g = state.goodBadNeutral == 0 ? ACCENT_G : color.getG();
            double b = state.goodBadNeutral == 0 ? ACCENT_B : color.getB();
            ui.DrawTextureScaledCol(null, 0, y + size - 3, size * Math.min(4, state.level) / 4.0, 3, r, g, b, 1);
            Texture icon = textures.getTexture(entry.getKey());
            if (icon != null) {
                double pad = Math.max(1, size / 12);
                ui.DrawTextureScaledCol(icon, pad, y + pad, size - pad * 2, size - pad * 2, 1, 1, 1, 1);
            }
            if (highlighted) {
                String title = character.getMoodles().getMoodleDisplayString(entry.getKey());
                String description = character.getMoodles().getMoodleDescriptionString(entry.getKey());
                TextManager text = TextManager.instance;
                int line = text.getFontHeight(UIFont.Small);
                int width = Math.max(text.MeasureStringX(UIFont.Small, title), text.MeasureStringX(UIFont.Small, description));
                panel(ui, -width - 22, y, width + 16, line * 2 + 10);
                ui.DrawText(UIFont.Small, title, -width - 14, y + 4, INK_R, INK_G, INK_B, 1);
                ui.DrawText(UIFont.Small, description, -width - 14, y + line + 4, 0.73, 0.80, 0.81, 1);
            }
        }
        return true;
    }

    private static void panel(UIElement ui, double x, double y, double w, double h) {
        ui.DrawTextureScaledCol(null, x, y, w, h, 0.068, 0.091, 0.104, 0.96);
    }
}
