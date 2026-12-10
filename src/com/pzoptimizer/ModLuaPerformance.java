package com.pzoptimizer;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;

/** Narrow fixes against known upstream Lua files. The Workshop copies stay untouched. */
final class ModLuaPerformance {
    private static final boolean ENABLED = LaunchOptimization.MOD_LUA_PERFORMANCE.enabled();

    private ModLuaPerformance() {}

    private record Edit(String from, String to) {
        String apply(String source) {
            int at = source.indexOf(from);
            if (at < 0 || source.indexOf(from, at + from.length()) >= 0) return null;
            return source.substring(0, at) + to + source.substring(at + from.length());
        }
    }

    enum Patch {
        SMARTER_STORAGE("Smarter Storage", "SmarterStorage", "client/smarterstorage.lua",
            "6dbcd8beb1b98c3bf4c2b008c24076b56636c9b325b868e0c5d4727a4ee5b5c9",
            new Edit("    if not self.backpacks then return end\n\n    local playerObj = getSpecificPlayer(self.player)\n",
                """
                if not self.backpacks then return end

                local panel = self.containerButtonPanel
                local controllers = JoypadState and JoypadState.players
                if panel and panel.javaObject and controllers and type(self.player) == "number"
                        and not self.joyfocus and not controllers[self.player + 1]
                        and not panel:isMouseOver() then return end
                local playerObj = getSpecificPlayer(self.player)
                """.indent(4))),

        PROXIMITY_INVENTORY("Proximity Inventory", "ProximityInventory", "client/proximityinventory/isinventorypage.lua",
            "5967d30fd0b2372230b7bbf0995cef0a976cda6daba5acb38205d5e5b37b3e03",
            new Edit("  for i = 1, #self.backpacks do\n", "  local highlightColor\n  for i = 1, #self.backpacks do\n"),
            new Edit("      parent:setHighlightColor(self.player, getCore():getObjectHighlitedColor())",
                "      highlightColor = highlightColor or getCore():getObjectHighlitedColor()\n"
                    + "      parent:setHighlightColor(self.player, highlightColor)")),

        IMMERSIVE_SNOW("Immersive Snow decals", "ImmersiveSnow", "client/immersivesnow/isnow_decals.lua",
            "b3127886d8cf0deddf57e7d9d6c371cb2857c304290744f10f5befc18702a1de",
            new Edit("                        and ax + ay >= vmin and bx + by <= vmax\n                    for i = 1, #list do\n",
                "                        and ax + ay >= vmin and bx + by <= vmax\n" + """
                local limit = #list
                if not inside then
                    if bx - ay < umin or ax - by > umax or bx + by < vmin or ax + ay > vmax then
                        limit = 0
                    else
                        local nx = math.max(ax - cx, cx - bx, 0)
                        local ny = math.max(ay - cy, cy - by, 0)
                        if nx * nx + ny * ny > r2 then limit = 0 end
                    end
                end
                for i = 1, limit do
                """.indent(20)),
            new Edit("                for i = 1, #list do\n                    local e = list[i]\n"
                    + "                    local dx, dy = e.x - cx, e.y - cy\n"
                    + "                    if not e.gone and not e.dead and dx * dx + dy * dy < r2 then\n",
                """
                local left, top = gx * CELL, gy * CELL
                local nearX = math.max(left - cx, cx - left - CELL, 0)
                local nearY = math.max(top - cy, cy - top - CELL, 0)
                local farX = math.max(math.abs(left - cx), math.abs(left + CELL - cx))
                local farY = math.max(math.abs(top - cy), math.abs(top + CELL - cy))
                local inside = farX * farX + farY * farY < r2
                local limit = nearX * nearX + nearY * nearY <= r2 and #list or 0
                for i = 1, limit do
                    local e = list[i]
                    local nearby = inside
                    if not nearby then
                        local dx, dy = e.x - cx, e.y - cy
                        nearby = dx * dx + dy * dy < r2
                    end
                    if not e.gone and not e.dead and nearby then
                """.indent(16))),

        IMMERSIVE_SNOW_FOOTPRINTS("Immersive Snow idle footprints", "ImmersiveSnow", "client/immersivesnow/isnow_footprints.lua",
            "abcf00bad9e6446203e6c0917d48eec2008198fb8d56aa0fde065f10f2f4b8b6",
            new Edit("local function onTick()\n    nowMs = getTimestampMs()\n    tickCounter = tickCounter + 1\n",
                """
                local function onTick()
                    tickCounter = tickCounter + 1
                    if not snowActive and not bloodAnywhere and not zombiesOn and #falls == 0 then return end
                    nowMs = getTimestampMs()
                """),
            new Edit("local function refreshSnowState()\n    snowActive = ISnow.Decals.snowActive()\n",
                """
                local function refreshSnowState()
                    local wasActive = snowActive or bloodAnywhere
                    snowActive = ISnow.Decals.snowActive()
                """),
            new Edit("        and ISnow.Blood.enabled()\n    if not snowActive then\n",
                """
                        and ISnow.Blood.enabled()
                    if not wasActive and (snowActive or bloodAnywhere) then nowMs = getTimestampMs() end
                    if not snowActive then
                """.indent(4))),

        PHUN_LEWT_JSON("PhunLewt JSON", "phunlewt2.1", "shared/phunlewt2/json.lua",
            "156781c7c7bf0a7683e34e2d1b73f85eb3370a972dd762b14562f88a35bc65b0",
            new Edit("local function decoder(source)\n",
                """
                local stringBoundary = "[" .. string.char(34, 92) .. "%z" .. string.char(1) .. "-" .. string.char(31) .. "]"
                local function decoder(source)
                """),
            new Edit("        while position <= length and source:sub(position, position):match('%s') do\n"
                    + "            position = position + 1\n        end\n",
                """
                if position <= length then
                    position = source:find('%S', position) or length + 1
                end
                """.indent(8)),
            new Edit("    local function parseString()\n        position = position + 1\n        local result = {}\n",
                """
                local function parseString()
                    position = position + 1
                    local boundary = source:find(stringBoundary, position)
                    if boundary and source:byte(boundary) == 34 then
                        local value = source:sub(position, boundary - 1)
                        position = boundary + 1
                        return value
                    end
                    local result = {}
                """.indent(4)));

        private final String label, modId, path, hash;
        private final Edit[] edits;

        Patch(String label, String modId, String file, String hash, Edit... edits) {
            this.label = label;
            this.modId = modId;
            this.path = "media/lua/" + file;
            this.hash = hash;
            this.edits = edits;
        }

        private boolean matches(String file, String sourceMod) {
            if (sourceMod != null && !sourceMod.isEmpty() && !modId.equalsIgnoreCase(sourceMod)) return false;
            return file.equals(path) || file.endsWith("/" + path);
        }

        String rewrite(String original) {
            String source = original.replace("\r\n", "\n");
            if (source.startsWith("\uFEFF")) source = source.substring(1);
            if (!hash.equals(digest(source))) return original;
            for (Edit edit : edits) {
                source = edit.apply(source);
                if (source == null) return original;
            }
            return source;
        }

        void logApplied() {
            PZOLogger.info("[ModLuaPerformance] Applied " + label + " optimization");
        }

        String label() {
            return label;
        }
    }

    private static final Patch[] PATCHES = Patch.values();

    static Patch find(String path, String modId) {
        if (!ENABLED || path == null) return null;
        String file = path.replace('\\', '/').toLowerCase(Locale.ROOT);
        for (Patch patch : PATCHES) {
            if (!patch.matches(file, modId)) continue;
            for (String active : GameCompat.modIds()) {
                if ("ChadOptimizer".equalsIgnoreCase(active)) return null;
            }
            return patch;
        }
        return null;
    }

    private static String digest(String source) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(source.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }
}
