-- Live Auto-60 FPS Dynamic Graphics Governor for SCFA (Android & Desktop Vulkan/D3D12).
-- Combines the engine's native per-frame dynamic render resolution (ren_RenderScale 0 + ren_RenderScaleFps 60 +
-- ren_RenderScaleFpsFloor 0.50 + ren_RenderScaleFast 1) with a 1 Hz hysteresis graphics-effect tier scaler (Tier 0..3)
-- that trims expensive GPU passes (bloom/atmosphere/grass/SSR -> AO/water/HDR/cascades -> shadows/relief) during
-- late-game heavy battles and smoothly restores the player's saved baseline once 60 FPS has headroom again.

local Prefs = import('/lua/user/prefs.lua')

local running = false
local thread = nil
local tier = 0 -- 0 = user's baseline, 1..3 = progressive dynamic GPU trim
local dropStreak = 0
local recoverStreak = 0
local lastFps = 0
local lastScale = 1
local paused = false

local supportedCache = {}
local function Supported(cmd)
    local cached = supportedCache[cmd]
    if cached ~= nil then
        return cached
    end
    local kind = type(ConTextMatches)
    if kind ~= 'function' and kind ~= 'cfunction' then
        supportedCache[cmd] = false
        return false
    end
    local ok, matches = pcall(ConTextMatches, cmd)
    if not ok or type(matches) ~= 'table' then
        supportedCache[cmd] = false
        return false
    end
    for _, name in ipairs(matches) do
        if name == cmd then
            supportedCache[cmd] = true
            return true
        end
    end
    supportedCache[cmd] = false
    return false
end

local function Exec(cmd, val)
    if Supported(cmd) then
        ConExecute(cmd .. ' ' .. tostring(val))
    end
end

function IsEnabled()
    local v = Prefs.GetOption('scfa_auto60_enabled')
    return v == 1 or v == true or v == '1' or v == 'true'
end

function SetPaused(on)
    paused = on and true or false
    if paused and tier > 0 then
        tier = 0
        RestoreBaseline()
    end
end

function GetState()
    return {
        enabled = IsEnabled(),
        running = running,
        tier = tier,
        fps = lastFps,
        renderScale = lastScale,
    }
end

--- Applies the engine's native 60 FPS dynamic render resolution target.
local function EnableNativeDynRes()
    Exec('ren_FrameRateLimit', 60)
    Exec('ren_RenderScale', 0)
    Exec('ren_RenderScaleFps', 60)
    Exec('ren_RenderScaleFpsFloor', 0.5)
    Exec('ren_RenderScaleFast', 1)
end

--- Restores the player's saved video options for every console variable the dynamic tier scaler can touch.
function RestoreBaseline()
    local opts = Prefs.GetFromCurrentProfile('options') or {}
    local function Num(k, fallback)
        local v = tonumber(opts[k])
        return v ~= nil and v or fallback
    end
    Exec('ren_BloomWide', Num('bloom_wide_level', 0))
    Exec('ren_Atmosphere', Num('atmosphere', 0))
    Exec('ren_Grass', Num('grass_tufts', 0))
    Exec('ren_DynamicLights', Num('dynamic_lights_optin', 0))
    Exec('ren_WaterSSR', Num('water_reflections', 0))
    Exec('ren_Ao', Num('ambient_occlusion', 0))
    local causticsMap = { [0] = 0, [1] = 25, [2] = 50, [3] = 100 }
    Exec('ren_WaterCaustics', causticsMap[Num('water_caustics', 0)] or 0)
    Exec('ren_WaterQuality', Num('water_quality', 0))
    Exec('ren_Hdr', Num('hdr', 0) > 0 and 1 or 0)
    Exec('ren_ShadowCascades', Num('shadow_cascades', 0))
    Exec('ren_TerrainTessellation', Num('ground_relief', 0))
    Exec('ren_WaterDetail', Num('water_detail', 0))
    local sq = Num('shadow_quality', 1)
    Exec('ren_Shadows', sq > 0 and 1 or 0)
    if IsEnabled() then
        EnableNativeDynRes()
    end
end

local function ApplyTier(newTier)
    tier = math.max(0, math.min(3, newTier))
    -- Always start from baseline so recovery cleanly restores higher tiers while keeping lower trims active.
    RestoreBaseline()
    if tier >= 1 then
        Exec('ren_BloomWide', 0)
        Exec('ren_Atmosphere', 0)
        Exec('ren_Grass', 0)
        Exec('ren_DynamicLights', 0)
        Exec('ren_WaterSSR', 0)
    end
    if tier >= 2 then
        Exec('ren_Ao', 0)
        Exec('ren_WaterCaustics', 0)
        Exec('ren_WaterQuality', 0)
        Exec('ren_Hdr', 0)
        Exec('ren_ShadowCascades', 0)
    end
    if tier >= 3 then
        Exec('ren_Shadows', 0)
        Exec('ren_TerrainTessellation', 0)
        Exec('ren_WaterDetail', 0)
        Exec('ren_RenderScale', 0.55)
    end
    LOG(string.format('AUTO-60: switched dynamic graphics tier -> %d (fps=%.1f, scale=%.0f%%)',
        tier, lastFps, lastScale * 100))
end

local function Loop()
    local perfStats = rawget(_G, 'ScfaPerf_Stats')
    if not perfStats then
        running = false
        return
    end
    if IsEnabled() and not paused then
        EnableNativeDynRes()
    end
    while running do
        WaitSeconds(1.0)
        if not running then
            break
        end
        if paused or not IsEnabled() then
            if tier > 0 then
                tier = 0
                RestoreBaseline()
            end
            dropStreak = 0
            recoverStreak = 0
        else
            local ok, st = pcall(perfStats)
            if ok and type(st) == 'table' and st.frameMs and st.frameMs > 0.5 then
                local fps = st.fps or (1000.0 / st.frameMs)
                local scale = st.renderScale or 1.0
                local gpuWait = st.gpuWaitMs or -1.0
                lastFps = fps
                lastScale = scale

                local gpuBound = (gpuWait > 1.2) or (scale <= 0.62) or (gpuWait < 0)
                if fps < 54.5 and gpuBound then
                    dropStreak = dropStreak + 1
                    recoverStreak = 0
                    if dropStreak >= 3 and tier < 3 then
                        dropStreak = 0
                        ApplyTier(tier + 1)
                    end
                elseif fps >= 58.2 and (tier == 3 or scale >= 0.72) then
                    recoverStreak = recoverStreak + 1
                    dropStreak = 0
                    if recoverStreak >= 8 and tier > 0 then
                        recoverStreak = 0
                        ApplyTier(tier - 1)
                    end
                else
                    dropStreak = 0
                    recoverStreak = 0
                end
            end
        end
    end
end

function Start()
    if not rawget(_G, 'ScfaPerf_Stats') then
        return
    end
    if running then
        if IsEnabled() and not paused then
            EnableNativeDynRes()
        end
        return
    end
    running = true
    tier = 0
    dropStreak = 0
    recoverStreak = 0
    thread = ForkThread(Loop)
    LOG('AUTO-60: governor started (enabled=' .. tostring(IsEnabled()) .. ')')
end

function Stop()
    running = false
    if thread then
        KillThread(thread)
        thread = nil
    end
    if tier > 0 then
        tier = 0
        RestoreBaseline()
    end
end

function SetEnabled(on)
    local val = on and 1 or 0
    local opts = Prefs.GetFromCurrentProfile('options')
    if type(opts) == 'table' then
        opts.scfa_auto60_enabled = val
        Prefs.SetToCurrentProfile('options', opts)
        SavePreferences()
    end
    dropStreak = 0
    recoverStreak = 0
    if on then
        EnableNativeDynRes()
        if not running and SessionIsActive() then
            Start()
        end
    else
        tier = 0
        RestoreBaseline()
    end
    LOG('AUTO-60: enabled -> ' .. tostring(on))
    return on and true or false
end

function Toggle()
    return SetEnabled(not IsEnabled())
end
