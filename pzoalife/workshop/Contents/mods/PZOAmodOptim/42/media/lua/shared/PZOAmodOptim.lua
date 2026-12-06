require "PZOApi"

local function active()
    if type(getActivatedMods) ~= "function" then return false end
    local mods = getActivatedMods()
    if not mods then return false end
    local required = { MPOptimizer = true, ProjectALifeNPCs = true, PZOAmodOptim = true }
    for index = 0, mods:size() - 1 do
        required[(tostring(mods:get(index)):gsub("^\\", ""))] = nil
    end
    return not (required.MPOptimizer or required.ProjectALifeNPCs or required.PZOAmodOptim)
end

local function bind()
    -- No A-Life version check: every A-Life file the engine uses is hash-pinned there and left alone if it changed
    if not active() or not PZOApi.isEngineActive() or type(PZOEngine.modApi) ~= "function" then return end
    local bridge = PZOEngine.modApi("alife.bind")
    if type(bridge) == "table" and type(bridge.shortlist) == "function" and type(bridge.opening) == "function" then
        PZOAmodOptimBridge = bridge
    end
end

local function tryBind()
    if not PZOAmodOptimBridge then
        local ok, err = pcall(bind)
        if not ok then print("[PZOAmodOptim] " .. tostring(err)) end
    end
    -- A-Life may load after this file, so the flag check goes in on whichever call finds it ready
    local api = PZOAmodOptimBridge
    if api and api.installFlags and ProjectALife then api.installFlags(ProjectALife) end
end

tryBind()
if Events and Events.OnGameStart then Events.OnGameStart.Add(tryBind) end
if Events and Events.OnServerStarted then Events.OnServerStarted.Add(tryBind) end
