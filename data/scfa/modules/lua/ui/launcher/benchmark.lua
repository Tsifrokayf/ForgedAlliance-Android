-- Built-in 2-Scene AI Bot Gameplay Benchmark & Auto-60 FPS Calibrator for SCFA.
-- Reuses the live Seton's Clutch menu battle (battle.lua + menubattle.lua) with full 3D rendering (Backdrop off)
-- to spawn and measure two deterministic real AI bot battles:
--   Scene 1 (Normal): ~90 T1/T2 tanks, shields, flak, gunships & interceptors clashing over the center bridge.
--   Scene 2 (Heavy):  ~230+ T3 siege bots, artillery, air fleets, naval ships + 4 Experimentals clashing live.
-- Measures real Avg FPS, 1% Low FPS, Frame ms, GPU wait ms, and Render Scale %, then computes and applies
-- a calibrated Auto-60 FPS graphics baseline + enables the live dynamic Auto-60 FPS governor (auto60.lua).

local LayoutHelpers = import('/lua/maui/layouthelpers.lua')
local Group = import('/lua/maui/group.lua').Group
local Prefs = import('/lua/user/prefs.lua')
local UIUtil = import('/lua/ui/uiutil.lua')
local Theme = import('/scfa/modules/lua/ui/launcher/theme.lua')
local Lang = import('/scfa/modules/lua/ui/launcher/lang.lua')
local Battle = import('/scfa/modules/lua/ui/launcher/battle.lua')
local Auto60 = import('/scfa/modules/lua/ui/game/auto60.lua')

local T = Lang.T
local C = Theme.Colors
local Scale = Theme.Scale

local kWarmupNormal = 2.0
local kMeasureNormal = 12.0
local kWarmupHeavy = 2.5
local kMeasureHeavy = 13.0

local state = nil -- active run table or nil

function IsRunning()
    return state ~= nil
end

local function ComputeStats(deltas, gpuSamples, scaleSamples)
    local n = table.getn(deltas)
    if n == 0 then
        return { frames = 0, avgFps = 0, low1Fps = 0, avgMs = 0, avgGpuMs = -1, avgScale = 1 }
    end
    local sorted = {}
    local sumSec = 0
    for i = 1, n do
        local d = deltas[i]
        sorted[i] = d
        sumSec = sumSec + d
    end
    table.sort(sorted)
    local avgSec = sumSec / n
    local avgMs = avgSec * 1000
    local avgFps = avgSec > 0.0001 and (1 / avgSec) or 0

    local worstCount = math.max(1, math.ceil(n * 0.01))
    local worstSum = 0
    for i = n - worstCount + 1, n do
        worstSum = worstSum + sorted[i]
    end
    local worstSec = worstSum / worstCount
    local low1Fps = worstSec > 0.0001 and (1 / worstSec) or 0

    local gpuSum, gpuN = 0, 0
    for _, g in gpuSamples do
        if g and g >= 0 then
            gpuSum = gpuSum + g
            gpuN = gpuN + 1
        end
    end
    local scaleSum, scaleN = 0, 0
    for _, s in scaleSamples do
        if s and s > 0 then
            scaleSum = scaleSum + s
            scaleN = scaleN + 1
        end
    end

    return {
        frames = n,
        avgFps = avgFps,
        low1Fps = low1Fps,
        avgMs = avgMs,
        avgGpuMs = gpuN > 0 and (gpuSum / gpuN) or -1,
        avgScale = scaleN > 0 and (scaleSum / scaleN) or 1,
    }
end

local function RecommendAuto60(normal, heavy)
    -- Choose baseline visual preset + render resolution + dynamic Auto-60 governor so real gameplay holds ~60 FPS.
    -- Factor in heavy.avgScale so a run that only held 58 FPS by dropping render scale to 50% gets calibrated honestly.
    local scaleH = math.max(0.5, math.min(1.0, heavy.avgScale or 1.0))
    local scaleN = math.max(0.5, math.min(1.0, normal.avgScale or 1.0))
    local effHeavy = heavy.avgFps * scaleH
    local effNormal = normal.avgFps * scaleN
    local rec
    if heavy.avgFps >= 56 and heavy.low1Fps >= 45 and scaleH >= 0.85 then
        rec = {
            preset = 'enhanced',
            presetLabel = T('High'),
            renderScale = 0, -- Automatic with 60 FPS floor
            renderLabel = T('Automatic (up to 100%)'),
            shadow = 2,
            water = 2,
            ao = 1,
        }
    elseif effHeavy >= 38 and normal.avgFps >= 52 then
        rec = {
            preset = 'balanced',
            presetLabel = T('Medium'),
            renderScale = 0,
            renderLabel = T('Automatic (60 FPS hold)'),
            shadow = 1,
            water = 1,
            ao = 0,
        }
    elseif effNormal >= 36 then
        rec = {
            preset = 'balanced',
            presetLabel = T('Medium'),
            renderScale = 75,
            renderLabel = '75% + ' .. T('Hold frame rate') .. ' 60',
            shadow = 1,
            water = 0,
            ao = 0,
        }
    else
        rec = {
            preset = 'original',
            presetLabel = T('Low'),
            renderScale = 67,
            renderLabel = '67% + ' .. T('Hold frame rate') .. ' 60',
            shadow = 0,
            water = 0,
            ao = 0,
        }
    end
    if heavy.avgGpuMs >= 0 and heavy.avgMs > 1 then
        local ratio = heavy.avgGpuMs / heavy.avgMs
        rec.bottleneck = ratio >= 0.25 and T('GPU-bound') or T('CPU / Sim-bound')
    else
        rec.bottleneck = T('Balanced')
    end
    return rec
end

local function ApplyAuto60Recommendation(launcher, rec)
    local ok, why = pcall(function()
        local logic = import('/lua/options/optionsLogic.lua')
        local cur = logic.GetCurrent() or {}
        local nextOpts = {}
        for k, v in cur do
            nextOpts[k] = v
        end
        nextOpts.scfa_visual_preset = rec.preset
        nextOpts.shadow_quality = rec.shadow
        nextOpts.water_quality = rec.water
        nextOpts.water_reflections = rec.water >= 2 and 1 or 0
        nextOpts.ambient_occlusion = rec.ao
        nextOpts.render_scale = rec.renderScale
        nextOpts.render_scale_fps = 60
        nextOpts.render_scale_fast = 1
        nextOpts.frame_rate_limit = 60
        nextOpts.scfa_auto60_enabled = 1
        logic.SetCurrent(nextOpts)
        Auto60.SetEnabled(true)
        SavePreferences()
        if launcher and launcher.optionsView and launcher.optionsView.Load then
            launcher.optionsView:Load()
            launcher.optionsView:Paint()
        end
    end)
    if not ok then
        WARN('BENCHMARK: failed to apply Auto-60 profile: ' .. tostring(why))
    else
        LOG('BENCHMARK: applied Auto-60 profile (' .. tostring(rec.preset) .. ', scale=' .. tostring(rec.renderScale) .. ')')
    end
end

local function RestoreLauncher(launcher)
    Battle.SetBenchmarkLock(false)
    Battle.Backdrop(true)
    Auto60.SetPaused(false)
    if Battle.InBattle() then
        pcall(SimCallback, { Func = 'ScfaBenchmark', Args = { mode = 'cleanup' } })
    end
    if launcher then
        if launcher.body then
            launcher.body:SetAlpha(1, true)
        end
        if launcher.dim then
            launcher.dim:SetSolidColor(C.battleDim)
        end
        if launcher.blur then
            launcher.blur:Show()
        end
        if launcher.SetHomeEscape then
            launcher:SetHomeEscape()
        end
    end
end

local function DestroyLayer()
    if state and state.layer then
        pcall(function() state.layer:AbandonKeyboardFocus() end)
        pcall(function() state.layer:Destroy() end)
        state.layer = nil
    end
end

function Stop(keepResults)
    if not state then
        return
    end
    local launcher = state.launcher
    local thread = state.thread
    state.cancelled = true
    DestroyLayer()
    state = nil
    if thread then
        pcall(KillThread, thread)
    end
    RestoreLauncher(launcher)
    if not keepResults then
        LOG('BENCHMARK: stopped')
    end
end

local function ShowResultsDialog(launcher, normal, heavy, rec)
    if not launcher or not launcher.root then
        return
    end
    local root = launcher.root
    local overlay = Theme.Rect(root, 'b8040812')
    LayoutHelpers.FillParent(overlay, root)
    Theme.SizeFromEdges(overlay)
    overlay.Depth:Set(function() return root.Depth() + 620 end)
    overlay.HandleEvent = function() return true end

    local low = Theme.Low()
    local cardW = low and 560 or 640
    local cardH = low and 340 or 380
    local card = Theme.Panel(overlay, C.panel, C.accent)
    Theme.Brackets(card, C.accent)
    card.Width:Set(Scale(cardW))
    card.Height:Set(Scale(cardH))
    LayoutHelpers.AtCenterIn(card, overlay)
    card.Depth:Set(function() return overlay.Depth() + 2 end)

    local function Close()
        pcall(function() overlay:Destroy() end)
        if not Battle.Wanted() and Battle.InBattle() then
            -- Benchmark temporarily launched Seton's Clutch while background battle was off: return cleanly to front end.
            Battle.Backdrop(false)
            ExitGame()
            return
        end
        if launcher.SetHomeEscape then
            launcher:SetHomeEscape()
        end
    end
    import('/lua/ui/uimain.lua').SetEscapeHandler(Close)

    local title = Theme.Text(card, T('Benchmark Results (AI Bots)'), low and 17 or 20, C.text, true)
    LayoutHelpers.AtLeftTopIn(title, card, 24, 18)

    local sub = Theme.Text(card,
        T('Seton\'s Clutch · Real AI combat · %s', rec.bottleneck),
        12, C.muted)
    LayoutHelpers.AtLeftTopIn(sub, card, 24, low and 42 or 46)

    local function StatCard(leftOffset, heading, headingColor, st, sceneSub)
        local box = Theme.Panel(card, C.field, C.line)
        box.Width:Set(Scale(math.floor((cardW - 64) / 2)))
        box.Height:Set(Scale(low and 112 or 126))
        LayoutHelpers.AtLeftTopIn(box, card, leftOffset, low and 68 or 78)

        local h = Theme.Text(box, heading, 13, headingColor, true)
        LayoutHelpers.AtLeftTopIn(h, box, 14, 10)
        local desc = Theme.Text(box, sceneSub, 11, C.subtle)
        LayoutHelpers.AtLeftTopIn(desc, box, 14, 28)

        local big = Theme.Text(box, string.format('%.1f FPS', st.avgFps), low and 22 or 26, C.text, true)
        LayoutHelpers.AtLeftTopIn(big, box, 14, low and 48 or 52)

        local detText = string.format('1%% Low: %.1f FPS  ·  %.1f ms', st.low1Fps, st.avgMs)
        local det = Theme.Text(box, detText, 12, C.muted)
        LayoutHelpers.AtLeftTopIn(det, box, 14, low and 80 or 88)

        local extra = st.avgGpuMs >= 0
            and string.format('GPU: %.1f ms  ·  Scale: %.0f%%', st.avgGpuMs, st.avgScale * 100)
            or string.format('Frames: %d  ·  Scale: %.0f%%', st.frames, st.avgScale * 100)
        local det2 = Theme.Text(box, extra, 11, C.subtle)
        LayoutHelpers.AtLeftTopIn(det2, box, 14, low and 95 or 105)
    end

    local halfW = math.floor((cardW - 64) / 2)
    StatCard(24, T('Normal Scene'), C.accent, normal, T('~90 T1/T2 tanks, shields & air'))
    StatCard(24 + halfW + 16, T('Heavy Scene'), C.gold, heavy, T('~230+ T3, naval & 4 Experimentals'))

    -- Calibrated Auto-60 FPS recommendation box
    local recBox = Theme.Panel(card, Theme.WithAlpha(C.accent, 0.10), C.accent)
    recBox.Left:Set(function() return card.Left() + Scale(24) end)
    recBox.Right:Set(function() return card.Right() - Scale(24) end)
    recBox.Top:Set(function() return card.Top() + Scale(low and 192 or 218) end)
    recBox.Height:Set(Scale(low and 78 or 86))
    recBox.Width:Set(function() return recBox.Right() - recBox.Left() end)

    local recTitle = Theme.Text(recBox, T('Recommended Auto-60 FPS setup'), 13, C.accent, true)
    LayoutHelpers.AtLeftTopIn(recTitle, recBox, 14, 10)
    local recLine1 = Theme.Text(recBox,
        T('Preset: %s  ·  Render: %s', rec.presetLabel, rec.renderLabel),
        13, C.text)
    LayoutHelpers.AtLeftTopIn(recLine1, recBox, 14, 32)
    local recLine2 = Theme.Text(recBox,
        T('Enables live dynamic resolution + Auto-60 GPU effect scaling during heavy battles.'),
        10.5, C.muted)
    LayoutHelpers.AtLeftTopIn(recLine2, recBox, 14, 54)

    -- Action buttons
    local applyBtn = Theme.Button(card, T('Apply Auto-60 FPS'), function()
        ApplyAuto60Recommendation(launcher, rec)
        Close()
    end, 'primary', { width = 220, icon = 'check' })
    LayoutHelpers.AtRightBottomIn(applyBtn, card, 24, 18)

    local againBtn = Theme.Button(card, T('Run again'), function()
        Close()
        Start(launcher)
    end, 'secondary', { width = 130 })
    againBtn.Right:Set(function() return applyBtn.Left() - Scale(10) end)
    LayoutHelpers.AtBottomIn(againBtn, card, 18)

    local closeBtn = Theme.Button(card, T('Close'), Close, 'ghost', { width = 110 })
    LayoutHelpers.AtLeftBottomIn(closeBtn, card, 24, 18)
end

function OnSync(data)
    if not state or type(data) ~= 'table' then
        return
    end
    if data.error then
        state.syncError = data.error
        return
    end
    if data.x and data.z then
        state.center = { x = data.x, y = data.y or 0, z = data.z }
        state.spawned = data.units or 0
        state.syncedPhase = data.phase
    end
end

function Start(launcher)
    if state then
        return
    end
    if not launcher or not launcher.root then
        return
    end
    if not Battle.InBattle() then
        -- Automatically launch Seton's Clutch behind the launcher and start Scene 1 as soon as it loads!
        local started = Battle.StartForBenchmark()
        if not started then
            UIUtil.QuickDialog(GetFrame(0),
                T('Could not start Seton\'s Clutch for the AI bot benchmark.'),
                T('OK'), function() end, nil, nil, nil, nil, true, { worldCover = true, enterButton = 1, escapeButton = 1 })
        else
            LOG('BENCHMARK: launching Seton\'s Clutch for AI bot benchmark')
        end
        return
    end

    if launcher.watching then
        launcher:WatchBattle(false)
    end

    Auto60.SetPaused(true)
    Battle.SetBenchmarkLock(true)
    Battle.Backdrop(false)

    if launcher.body then
        launcher.body:SetAlpha(0, true)
    end
    if launcher.dim then
        launcher.dim:SetSolidColor('00000000')
    end
    if launcher.blur then
        launcher.blur:Hide()
    end

    local root = launcher.root
    local layer = Theme.Rect(root, '00000000')
    LayoutHelpers.FillParent(layer, root)
    Theme.SizeFromEdges(layer)
    layer.Depth:Set(function() return root.Depth() + 500 end)
    layer.HandleEvent = function(self, event)
        if event.Type == 'KeyDown' and event.KeyCode == 27 then -- Esc
            Stop()
            return true
        end
        return false
    end
    Theme.ReleaseTextFields()
    layer:AcquireKeyboardFocus(true)
    import('/lua/ui/uimain.lua').SetEscapeHandler(function() Stop() end)

    -- Compact translucent top-center benchmark HUD pill
    local pill = Theme.Panel(layer, 'd808101c', C.accent)
    pill.Width:Set(Scale(460))
    pill.Height:Set(Scale(86))
    LayoutHelpers.AtHorizontalCenterIn(pill, layer)
    LayoutHelpers.AtTopIn(pill, layer, 20)
    pill.Depth:Set(function() return layer.Depth() + 2 end)

    local phaseText = Theme.Text(pill, T('Preparing AI Bot Benchmark...'), 14, C.accent, true)
    LayoutHelpers.AtLeftTopIn(phaseText, pill, 16, 12)
    phaseText.Depth:Set(function() return pill.Depth() + 2 end)

    local cancelBtn = Theme.Button(pill, T('Cancel'), function() Stop() end, 'ghost', { width = 92 })
    LayoutHelpers.AtRightTopIn(cancelBtn, pill, 10, 6)
    cancelBtn.Depth:Set(function() return pill.Depth() + 4 end)

    local metricsText = Theme.Text(pill, '-- FPS  ·  Avg --  ·  1% Low --  ·  -- ms', 12, C.text)
    LayoutHelpers.AtLeftTopIn(metricsText, pill, 16, 38)
    metricsText.Depth:Set(function() return pill.Depth() + 2 end)

    local track = Theme.Rect(pill, '60304458')
    track.Left:Set(function() return pill.Left() + Scale(16) end)
    track.Right:Set(function() return pill.Right() - Scale(16) end)
    track.Top:Set(function() return pill.Bottom() - Scale(18) end)
    track.Height:Set(Scale(6))
    track.Width:Set(function() return track.Right() - track.Left() end)
    track.Depth:Set(function() return pill.Depth() + 2 end)
    track:DisableHitTest()

    local fill = Theme.Rect(track, C.accent)
    fill.Left:Set(track.Left)
    fill.Top:Set(track.Top)
    fill.Height:Set(track.Height)
    fill.Width:Set(2)
    fill.Depth:Set(function() return track.Depth() + 1 end)
    fill:DisableHitTest()

    state = {
        launcher = launcher,
        layer = layer,
        phase = 'init',
        phaseStarted = GetSystemTimeSeconds(),
        center = { x = 512, y = 25, z = 512 },
        spawned = 0,
        heading = 0.5,
        normalDeltas = {},
        normalGpu = {},
        normalScale = {},
        heavyDeltas = {},
        heavyGpu = {},
        heavyScale = {},
        cancelled = false,
        lastHudAt = 0,
    }

    local perfStats = rawget(_G, 'ScfaPerf_Stats')

    -- Per-frame camera sweep + exact frame delta collector
    layer.OnFrame = function(self, delta)
        if not state or state.cancelled then
            return
        end
        local now = GetSystemTimeSeconds()
        local elapsed = now - state.phaseStarted
        local validDelta = delta and delta > 0.0005 and delta < 0.5

        -- Collect real frame timings during measuring phases
        if validDelta then
            local gpuMs, rScale = -1, 1
            if perfStats then
                local ok, st = pcall(perfStats)
                if ok and type(st) == 'table' then
                    gpuMs = st.gpuWaitMs or -1
                    rScale = st.renderScale or 1
                end
            end
            if state.phase == 'normal_measure' then
                table.insert(state.normalDeltas, delta)
                table.insert(state.normalGpu, gpuMs)
                table.insert(state.normalScale, rScale)
            elseif state.phase == 'heavy_measure' then
                table.insert(state.heavyDeltas, delta)
                table.insert(state.heavyGpu, gpuMs)
                table.insert(state.heavyScale, rScale)
            end
        end

        -- Smooth cinematic orbital sweep over the active AI bot clash
        local cam = GetCamera('WorldCamera')
        if cam and state.center then
            state.heading = state.heading + (delta or 0.016) * 0.16
            local isHeavy = state.phase == 'heavy_warmup' or state.phase == 'heavy_measure'
            local zoom = isHeavy and (76 - math.min(20, elapsed * 1.4)) or (60 - math.min(14, elapsed * 1.1))
            local pitch = isHeavy and 0.54 or 0.60
            local c = state.center
            cam:MoveTo(Vector(c.x, c.y or 20, c.z), { state.heading, pitch, 0 }, zoom, 0.12)
        end

        -- Refresh HUD at ~4 Hz
        if now - state.lastHudAt >= 0.25 then
            state.lastHudAt = now
            local liveFps = validDelta and (1 / delta) or 0
            local rScalePct = 100
            if perfStats then
                local ok, st = pcall(perfStats)
                if ok and type(st) == 'table' and st.renderScale then
                    rScalePct = math.floor(st.renderScale * 100 + 0.5)
                end
            end
            local frac = 0
            if state.phase == 'normal_warmup' then
                Theme.SetText(phaseText, T('Scene 1/2: Normal (spawning bots...)'))
                Theme.SetColor(phaseText, C.accent)
                Theme.SetText(metricsText, string.format('%.0f FPS  ·  %d units  ·  Scale %d%%', liveFps, state.spawned, rScalePct))
                frac = 0.05
            elseif state.phase == 'normal_measure' then
                local left = math.max(0, math.ceil(kMeasureNormal - elapsed))
                local st = ComputeStats(state.normalDeltas, state.normalGpu, state.normalScale)
                Theme.SetText(phaseText, T('Scene 1/2: Normal  (%ds)', left))
                Theme.SetColor(phaseText, C.accent)
                Theme.SetText(metricsText, string.format('%.0f FPS · Avg %.1f · 1%% %.1f · %.1f ms · %d%%',
                    liveFps, st.avgFps, st.low1Fps, st.avgMs, rScalePct))
                frac = 0.05 + 0.45 * math.min(1, elapsed / kMeasureNormal)
            elseif state.phase == 'heavy_warmup' then
                Theme.SetText(phaseText, T('Scene 2/2: Heavy (spawning Experimentals...)'))
                Theme.SetColor(phaseText, C.gold)
                Theme.SetText(metricsText, string.format('%.0f FPS  ·  %d units  ·  Scale %d%%', liveFps, state.spawned, rScalePct))
                frac = 0.52
            elseif state.phase == 'heavy_measure' then
                local left = math.max(0, math.ceil(kMeasureHeavy - elapsed))
                local st = ComputeStats(state.heavyDeltas, state.heavyGpu, state.heavyScale)
                Theme.SetText(phaseText, T('Scene 2/2: Heavy  (%ds)', left))
                Theme.SetColor(phaseText, C.gold)
                Theme.SetText(metricsText, string.format('%.0f FPS · Avg %.1f · 1%% %.1f · %.1f ms · %d%%',
                    liveFps, st.avgFps, st.low1Fps, st.avgMs, rScalePct))
                frac = 0.52 + 0.48 * math.min(1, elapsed / kMeasureHeavy)
            end
            local fullW = math.max(10, track.Right() - track.Left())
            fill.Width:Set(math.max(2, math.floor(fullW * frac)))
            fill:SetSolidColor(frac >= 0.50 and C.gold or C.accent)
        end
    end
    layer:SetNeedsFrameUpdate(true)

    -- Orchestrate Scene 1 (Normal) -> Scene 2 (Heavy) -> Results
    state.thread = ForkThread(function()
        local function Alive()
            return state ~= nil and not state.cancelled and Battle.InBattle()
        end

        -- Scene 1: Normal AI Bot Combat
        state.phase = 'normal_warmup'
        state.phaseStarted = GetSystemTimeSeconds()
        SimCallback({ Func = 'ScfaBenchmark', Args = { mode = 'normal' } })
        WaitSeconds(kWarmupNormal)
        if not Alive() then Stop(); return end

        state.phase = 'normal_measure'
        state.phaseStarted = GetSystemTimeSeconds()
        WaitSeconds(kMeasureNormal)
        if not Alive() then Stop(); return end

        -- Scene 2: Heavy Late-Game + 4 Experimentals AI Bot Combat
        state.phase = 'heavy_warmup'
        state.phaseStarted = GetSystemTimeSeconds()
        SimCallback({ Func = 'ScfaBenchmark', Args = { mode = 'heavy' } })
        WaitSeconds(kWarmupHeavy)
        if not Alive() then Stop(); return end

        state.phase = 'heavy_measure'
        state.phaseStarted = GetSystemTimeSeconds()
        WaitSeconds(kMeasureHeavy)
        if not Alive() then Stop(); return end

        local normal = ComputeStats(state.normalDeltas, state.normalGpu, state.normalScale)
        local heavy = ComputeStats(state.heavyDeltas, state.heavyGpu, state.heavyScale)
        local rec = RecommendAuto60(normal, heavy)
        LOG(string.format('BENCHMARK DONE: Normal=%.1f FPS (1%% %.1f) | Heavy=%.1f FPS (1%% %.1f) | Rec=%s',
            normal.avgFps, normal.low1Fps, heavy.avgFps, heavy.low1Fps, tostring(rec.preset)))

        -- Clean up benchmark runner and open results modal over restored launcher
        local host = state.launcher
        DestroyLayer()
        state = nil
        RestoreLauncher(host)
        ShowResultsDialog(host, normal, heavy, rec)
    end)
end
