if isClient() then return end

local reported = false
local listeningForNoise = false
local countingDeaths = false
local capturedSound = false
local inputs = {}

local function clearSound()
    inputs.SoundX = nil
    inputs.SoundY = nil
    inputs.SoundHour = nil
    capturedSound = false
end

local function clearCombat()
    local engine = PZOEngine
    if engine and type(engine.modApi) == "function" then
        engine.modApi("hordes.clearCombat")
    end
end

local function worldSound(x, y, z, radius, volume, source)
    if radius < 50 or volume <= 0 or isClient() then return end
    if capturedSound and x == inputs.SoundX and y == inputs.SoundY then return end
    if source and instanceof(source, "IsoZombie") then return end
    inputs.SoundX = x
    inputs.SoundY = y
    inputs.SoundHour = getGameTime():getWorldAgeHours()
    capturedSound = true
end

local function zombieDead(zombie)
    if isClient() then return end
    local engine = PZOEngine
    if engine and type(engine.modApi) == "function" then
        engine.modApi("hordes.death", zombie)
    end
end

local function sync(settings)
    local enabled = settings and settings.Enabled == true and not isClient()
    local follow = enabled and settings.FollowNoise == true or false
    local recover = enabled and settings.BreathingRoom == true or false
    if follow ~= listeningForNoise then
        if follow then
            Events.OnWorldSound.Add(worldSound)
        else
            Events.OnWorldSound.Remove(worldSound)
            clearSound()
        end
        listeningForNoise = follow
    end
    if recover ~= countingDeaths then
        if recover then
            Events.OnZombieDead.Add(zombieDead)
        else
            Events.OnZombieDead.Remove(zombieDead)
            clearCombat()
        end
        countingDeaths = recover
    end
    return enabled
end

local function onWorldInit()
    clearSound()
    if countingDeaths then clearCombat() end
    sync(SandboxVars and SandboxVars.PZOHordes)
end

local function pulse()
    if isClient() then return end
    local settings = SandboxVars and SandboxVars.PZOHordes
    if not sync(settings) then return end
    capturedSound = false
    inputs.FollowNoise = listeningForNoise
    inputs.BreathingRoom = countingDeaths
    inputs.AfterDark = settings.AfterDark == true
    local engine = PZOEngine
    if engine and type(engine.modApi) == "function" then
        if engine.modApi("hordes.pulse", settings.IntervalHours, settings.MaxZombies, inputs) == true then
            return
        end
    end
    if not reported then
        reported = true
        print("[PZO Hordes] Scheduler unavailable. Check the host PZO engine and companion jar.")
    end
end

Events.OnInitGlobalModData.Add(onWorldInit)
Events.EveryTenMinutes.Add(pulse)
