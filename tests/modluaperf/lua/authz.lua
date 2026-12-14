-- Runs after the spawner file. Every square of a small box goes through each registered LoadGridsquare handler; a
-- square counts as reached when the handler got past its coordinate check (it asks for the square's objects).
local reached, seen = {}, {}
local function list()
    return { size = function() return 0 end, get = function() return nil end }
end
local function square(x, y, z)
    local key = x .. "," .. y .. "," .. z
    return {
        getX = function() return x end,
        getY = function() return y end,
        getZ = function() return z end,
        getObjects = function()
            if not seen[key] then seen[key] = 0; reached[#reached + 1] = key end
            seen[key] = seen[key] + 1
            return list()
        end,
        getWorldObjects = list,
    }
end
local handlers = Events.LoadGridsquare.list
for x = 98, 103 do
    for y = 198, 203 do
        for z = 0, 1 do
            local sq = square(x, y, z)
            for i = 1, #handlers do handlers[i](sq) end
        end
    end
end
local out = { "handlers=" .. #handlers }
for i = 1, #reached do out[#out + 1] = reached[i] .. "x" .. seen[reached[i]] end
RESULT = table.concat(out, " ")
