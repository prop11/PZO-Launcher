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
        INVENTORY_SORT("Inventory transfer weight sort", "", "client/isui/isinventorypane.lua",
            "eb1120c23368842ce8f73c2c1e050e52b0dc9ed7fafb621a2d1bdd0f3c12b7d4",
            new Edit("local wa = a[1]:getUnequippedWeight()\n\t\tlocal wb = b[1]:getUnequippedWeight()",
                "local wa = weightForSort(a[1])\n\t\tlocal wb = weightForSort(b[1])"),
            new Edit("\ttimSort(sorted, function(a,b)\n",
                "\tlocal weights = {}; local function weightForSort(item) local weight = weights[item];"
                    + " if weight == nil then weight = PZOInventorySortWeight(item, timSort) or false; weights[item] = weight end;"
                    + " if weight == false then return item:getUnequippedWeight() end; return weight end; timSort(sorted, function(a,b)\n")),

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
                """.indent(4))),

        // The handler is added to LoadGridsquare twice, so it ran twice per square, building a string key and asking a
        // Java ArrayList each time. The second run never spawned anything (the first left its marker object).
        // String coordinates still go through the mod's own key check.
        AUTHENTIC_Z_GROUND_SPAWNER("Authentic Z ground item spawner", "Authentic Z - Current|AuthenticZLite",
            "client/authenticz_grounditemspawner.lua",
            "c07ed02d115970307c68e6cc3fda471f5916267781241af4eb8286c5454cbba1",
            new Edit("local allCoords   = ArrayList.new()\n",
                "local allCoords   = ArrayList.new()\nlocal fastCoords, fastOk = {}, true\n"),
            new Edit("        if not allCoords:contains(key) then\n            allCoords:add(key)\n        end\n",
                """
                if not allCoords:contains(key) then
                    allCoords:add(key)
                end
                local fx, fy, fz = tonumber(data.x), tonumber(data.y), tonumber(data.z)
                if fx == nil or fy == nil or fz == nil then
                    fastOk = false
                else
                    fastCoords[fx] = fastCoords[fx] or {}
                    fastCoords[fx][fy] = fastCoords[fx][fy] or {}
                    fastCoords[fx][fy][fz] = true
                end
                """.indent(8)),
            new Edit("    local x = square:getX()\n    local y = square:getY()\n    local z = square:getZ()\n"
                    + "    local key = x .. \"|\" .. y .. \"|\" .. z\n\n"
                    + "    -- Ignore every square that isn't registered with the spawner.\n"
                    + "    if not allCoords:contains(key) then\n        return\n    end\n",
                """
                local x = square:getX()
                local fast
                if fastOk then
                    fast = fastCoords[x]
                    if fast == nil then return end
                end
                local y = square:getY()
                local z = square:getZ()
                if fastOk then
                    fast = fast[y]
                    if fast == nil or fast[z] == nil then return end
                else
                    local key = x .. "|" .. y .. "|" .. z
                    if not allCoords:contains(key) then
                        return
                    end
                end
                """.indent(4)),
            new Edit("end\nEvents.LoadGridsquare.Add(onLoadGridSquare)\n--", "end\n--")),

        // Three Java calls per object from Lua on every loaded square, and on a 33x33 box around the player every 150
        // ticks. Squares without a pump now leave after one Java call; pump squares run the mod's own loop.
        GAS_PUMP_INDICATOR("Gas Pump Indicator square scan", "GasPumpIndicator", "client/gaspumpindicator.lua",
            "d1479adf644b288f08bc4c372b37c97521fda560cd958bee92415773a77f7bf4", true,
            new Edit("local function registerSquare(square)\n    if not square then return end\n",
                """
                local function registerSquare(square)
                    if not square then return end
                    local find = PZOSquareSprite
                    if find and find(square, PUMP_POS) == nil then return end
                """)),

        // Every square of a building built the building's key from two Java calls and a concat. The key is now kept
        // per building; the handled checks stay as they were, since console commands can clear them.
        PROPANE_CABINET_SPAWN("Propane Exchange Cabinet building key", "PropaneExchangeCabinet",
            "server/propanecabinetspawn.lua",
            "328394a47dcfac9b01ec3ccf2a08ef2bb74818da9c58da8e9f4fcf51d78c3080",
            new Edit("local function onLoadGridsquare(square)\n    if not modActive() then return end\n",
                "local pzoKeyOf = {}\nlocal function onLoadGridsquare(square)\n    if not modActive() then return end\n"),
            new Edit("    local bDef = building:getDef()\n    if not bDef then return end\n\n    local key = buildingKey(bDef)\n",
                """
                local bDef = building:getDef()
                if not bDef then return end

                local key = pzoKeyOf[bDef]
                if key == nil then
                    key = buildingKey(bDef)
                    pzoKeyOf[bDef] = key
                end
                """.indent(4))),

        // Two tostring calls and a concat on every loaded square to look up forced vehicle spawns. A number index of
        // the spawn table now answers no for nearly every square; it's rebuilt when the table is swapped or addInternal
        // adds a spawn, and a key that isn't a plain "x_y" falls back to the mod's own lookup.
        DAMN_SPAWNS("damnlib forced spawn lookup", "damnlib", "server/damn_spawns.lua",
            "b77ae1f8adeaac04cd951b37171417778807875d5ae98c5b1cd79caa3a2c958a",
            new Edit("            local xy = tostring(x) .. \"_\" .. tostring(y);\n",
                "            local xy = tostring(x) .. \"_\" .. tostring(y);\n"
                    + "            DAMN.Spawns.pzoVersion = (DAMN.Spawns.pzoVersion or 0) + 1;\n"),
            new Edit("function DAMN.Spawns:checkSquare(square)\n    local squareConfig = ",
                """
                local pzoIndex = nil

                local function pzoSpawnIndex(byLocation)
                    local index = { of = byLocation, version = DAMN.Spawns.pzoVersion, usable = true, xs = {} }
                    for key in pairs(byLocation) do
                        local x, y = nil, nil
                        if type(key) == "string" then
                            local a, b = string.match(key, "^(.+)_(.+)$")
                            if a ~= nil then
                                x, y = tonumber(a), tonumber(b)
                                if x == nil or y == nil or tostring(x) ~= a or tostring(y) ~= b then x = nil end
                            end
                        end
                        if x == nil or y == nil then
                            index.usable = false
                            return index
                        end
                        local ys = index.xs[x]
                        if ys == nil then
                            ys = {}
                            index.xs[x] = ys
                        end
                        ys[y] = true
                    end
                    return index
                end

                function DAMN.Spawns:checkSquare(square)
                    local byLocation = DAMN.Spawns["byLocation"]
                    local index = pzoIndex
                    if index == nil or index.of ~= byLocation or index.version ~= DAMN.Spawns.pzoVersion then
                        index = pzoSpawnIndex(byLocation)
                        pzoIndex = index
                    end
                    if index.usable then
                        local ys = index.xs[square:getX()]
                        if ys == nil or ys[square:getY()] == nil then return true end
                    end
                """ + "    local squareConfig = "));

        private final String label, path, hash;
        private final String[] modIds;
        private final boolean squareHelper;
        private final Edit[] edits;

        Patch(String label, String modIds, String file, String hash, Edit... edits) {
            this(label, modIds, file, hash, false, edits);
        }

        Patch(String label, String modIds, String file, String hash, boolean squareHelper, Edit... edits) {
            this.label = label;
            this.modIds = modIds.split("\\|");
            this.path = "media/lua/" + file;
            this.hash = hash;
            this.squareHelper = squareHelper;
            this.edits = edits;
        }

        private boolean matches(String file, String sourceMod) {
            if (sourceMod != null && !sourceMod.isEmpty() && !ownedBy(sourceMod)) return false;
            return file.equals(path) || file.endsWith("/" + path);
        }

        private boolean ownedBy(String sourceMod) {
            for (String id : modIds) {
                if (id.equalsIgnoreCase(sourceMod)) return true;
            }
            return false;
        }

        /** Puts the Java helpers the patched script calls into the Lua environment. */
        void prepare(se.krka.kahlua.vm.KahluaTable env) {
            if (squareHelper) LuaSquareScan.install(env);
            if (this == INVENTORY_SORT) InventorySortWeight.install(env);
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
