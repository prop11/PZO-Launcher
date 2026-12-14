-- Runs after DAMN_Spawns.lua. Records which squares reach the spawn checks and what checkSquare returns, through
-- spawns added before the first square, a spawn added later, a swapped spawn table and a key that isn't "x_y".
local hits = {}
DAMN.Spawns.checkIfDone = function(self, cfg)
    hits[#hits + 1] = tostring(cfg.mdKey)
    return true
end
local function square(x, y)
    return { getX = function() return x end, getY = function() return y end }
end
local out = {}
local function scan(tag)
    for x = 98, 104 do
        for y = 198, 204 do
            local r = DAMN.Spawns:checkSquare(square(x, y))
            if r ~= true then out[#out + 1] = tag .. ":" .. x .. "_" .. y .. "=" .. tostring(r) end
        end
    end
    out[#out + 1] = tag .. " hits " .. table.concat(hits, ",")
    hits = {}
end

DAMN.Spawns:add("Base.Car", 100, 200, {})
DAMN.Spawns:add("Base.Car", 100.5, 201, {})
DAMN.Spawns:add("Base.Car", 3000, 4000, {})
DAMN.Spawns:add("Missing", 101, 201, {})
scan("first")
DAMN.Spawns:add("Base.Car", 101, 202, {})
scan("added")
DAMN.Spawns["byLocation"] = { ["102_203"] = { mdKey = "102_203" } }
scan("swapped")
DAMN.Spawns["byLocation"] = { ["foo"] = { mdKey = "foo" }, ["103_204"] = { mdKey = "103_204" } }
scan("oddkey")
RESULT = table.concat(out, " | ")
