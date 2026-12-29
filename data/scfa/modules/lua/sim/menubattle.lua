-- The launcher's background battle, in the sim (game option ScfaMenuBattle): AI armies fight behind the launcher.
-- The player has no army (they watch: the focus goes to no army, the map has no fog). The armies' start positions go
-- to the UI's camera once (Sync.ScfaBattleSpawns, for its opening shot), every few seconds the busiest place (where
-- units of two armies meet) goes after them (Sync.ScfaBattleFocus), and an army that has lost everything gets its
-- commander back at its start, so the fight goes on for as long as the launcher shows. A human army, if a launch
-- gives one, is emptied once its commander has warped in.
--
-- The launcher's Units page can ask to see a unit (the sim callback ScfaBattleShowcase {bp=}): the answer
-- (Sync.ScfaBattleShowcase) is a live one of that kind, the one in a fight first; with none on the map, one is brought
-- in for an army of its faction, a little out from that army's start (a ship or a naval structure on the nearest
-- water), and fights on until the 3D view closes or shows another kind ({release=true}), when it goes.

local ScenarioUtils = import('/lua/sim/scenarioutilities.lua')

local kCell = 48            -- the grid the busiest place is found on (map units)
local kFocusSeconds = 7     -- how often the camera gets a new place
local kRespawnSeconds = 20  -- an army without units this long gets its commander back
local kCommanders = { 'uel0001', 'ual0001', 'url0001', 'xsl0001' }

local function Watcher(brain)
    return brain.BrainType == 'Human'
end

--- The busiest place: the grid cell with most mobile units, two armies in it counting thrice; nil on an empty map.
local function Busiest(size)
    local units = GetUnitsInRect(Rect(0, 0, size[1], size[2])) or {}
    local cells = {}
    local best, bestScore = nil, 0
    for _, unit in units do
        if not unit.Dead and EntityCategoryContains(categories.MOBILE, unit) then
            local position = unit:GetPosition()
            local key = math.floor(position[1] / kCell) .. ':' .. math.floor(position[3] / kCell)
            local cell = cells[key]
            if not cell then
                cell = { x = 0, y = 0, z = 0, n = 0, count = 0, armies = {}, armyCount = 0 }
                cells[key] = cell
            end
            cell.x = cell.x + position[1]
            cell.y = cell.y + position[2]
            cell.z = cell.z + position[3]
            cell.n = cell.n + 1 -- the units the place's middle is the average of
            cell.count = cell.count + 1
            local army = unit:GetArmy()
            if not cell.armies[army] then
                cell.armies[army] = true
                cell.armyCount = cell.armyCount + 1
            end
            -- Hurt units are in a fight.
            if unit:GetHealth() < unit:GetMaxHealth() then
                cell.count = cell.count + 1
            end
        end
    end
    for _, cell in cells do
        local score = cell.count * (cell.armyCount >= 2 and 6 or 1) -- a fight beats a bigger base
        if score > bestScore then
            best, bestScore = cell, score
        end
    end
    if not best then
        return nil
    end
    return { x = best.x / best.n, y = best.y / best.n, z = best.z / best.n, fight = best.armyCount >= 2,
        units = best.n }
end

local function Respawn(brain, index)
    local name = brain.Name
    local marker = ScenarioUtils.GetMarker(name)
    if not marker or not marker.position then
        return
    end
    local faction = brain:GetFactionIndex() or 1
    local bp = kCommanders[faction] or kCommanders[1]
    local p = marker.position
    local unit = CreateUnitHPR(bp, index, p[1], p[2], p[3], 0, 0, 0)
    if unit then
        LOG('MENU BATTLE: ' .. tostring(name) .. ' had nothing left; its commander is back')
    end
end

-- The Units page's showcase: how many units were brought in (at most kShowcaseLimit in a battle).
local kShowcaseLimit = 40
local kFactionIndex = { uef = 1, aeon = 2, cybran = 3, seraphim = 4, nomads = 5 }
local broughtCount = 0
local mapSize = { 512, 512 }

local function UnitIdOf(unit)
    local bp = unit:GetBlueprint()
    return bp and bp.BlueprintId and string.lower(bp.BlueprintId) or ''
end

--- A live unit of blueprint `id`: one in a fight (hurt) first.
local function LiveOne(id)
    local best = nil
    for _, unit in (GetUnitsInRect(Rect(0, 0, mapSize[1], mapSize[2])) or {}) do
        if not unit.Dead and not unit:IsBeingBuilt() and UnitIdOf(unit) == id then
            if unit:GetHealth() < unit:GetMaxHealth() then
                return unit
            end
            best = best or unit
        end
    end
    return best
end

--- Where a unit of `bp` comes in for an army starting at `start`: out from the start towards the map's middle (land
--- and air 30, structures 45), or for a ship the nearest water deep enough around the start, in rings out to 320 (none:
--- nil).
local function PlaceFor(bp, start)
    local cx, cz = mapSize[1] / 2, mapSize[2] / 2
    local dx, dz = cx - start[1], cz - start[3]
    local length = math.sqrt(dx * dx + dz * dz)
    if length < 1 then
        dx, dz, length = 1, 0, 1
    end
    dx, dz = dx / length, dz / length
    -- Ships, submarines, and structures that are built on water only (a naval factory, sonar, torpedo towers).
    local physics = bp.Physics or {}
    local naval = physics.MotionType == 'RULEUMT_Water' or physics.MotionType == 'RULEUMT_SurfacingSub'
    -- Where a structure may stand: once loaded, a table of layers, one layer's name, or the layers' bits (land 1,
    -- seabed 2, sub 4, water 8); on water and not on land is a naval one.
    local caps = physics.MotionType == 'RULEUMT_None' and physics.BuildOnLayerCaps
    if type(caps) == 'table' then
        naval = naval or (caps.LAYER_Water and not caps.LAYER_Land) and true or false
    elseif caps == 'Water' or caps == 'Sub' or caps == 'Seabed' or caps == 'LAYER_Water' then
        naval = true
    elseif tonumber(caps) then
        local bits = math.mod(tonumber(caps), 16)
        naval = naval or (math.mod(bits, 2) == 0 and bits >= 2)
    end
    if naval then
        -- Water under the whole of it: its middle and the corners of its footprint.
        local half = math.max(bp.Footprint and bp.Footprint.SizeX or 1, bp.Footprint and bp.Footprint.SizeZ or 1,
            bp.SizeX or 1, bp.SizeZ or 1) / 2 + 1
        local function Wet(x, z)
            return x > half + 4 and z > half + 4 and x < mapSize[1] - half - 4 and z < mapSize[2] - half - 4 and
                GetSurfaceHeight(x, z) > GetTerrainHeight(x, z) + 3
        end
        for radius = 16, 400, 12 do
            local points = math.max(12, math.floor(radius / 4))
            for i = 0, points - 1 do
                local angle = i / points * 6.2832
                local x, z = start[1] + math.cos(angle) * radius, start[3] + math.sin(angle) * radius
                if Wet(x, z) and Wet(x - half, z - half) and Wet(x + half, z - half) and Wet(x - half, z + half) and
                    Wet(x + half, z + half) then
                    return x, GetSurfaceHeight(x, z), z
                end
            end
        end
        return nil
    end
    local structure = bp.CategoriesHash and bp.CategoriesHash.STRUCTURE
    local out = structure and 45 or 30
    local x, z = start[1] + dx * out, start[3] + dz * out
    return x, GetTerrainHeight(x, z), z
end

--- Brings a unit of `id` into the battle for an army of its faction (any army when none is); nil, why on failure.
local function BringIn(id, bp)
    if broughtCount >= kShowcaseLimit then
        return nil, 'enough units were brought in already'
    end
    local faction = kFactionIndex[string.lower(bp.General and bp.General.FactionName or '')]
    local chosen = nil
    for index, brain in ArmyBrains do
        if not Watcher(brain) and not ArmyIsCivilian(index) and not brain:IsDefeated() then
            if brain:GetFactionIndex() == faction then
                chosen = chosen and chosen.faction and chosen or { index = index, brain = brain, faction = true }
            elseif not chosen then
                chosen = { index = index, brain = brain }
            end
        end
    end
    if not chosen then
        return nil, 'no army'
    end
    local marker = ScenarioUtils.GetMarker(chosen.brain.Name)
    if not marker or not marker.position then
        return nil, 'no start position'
    end
    local x, y, z = PlaceFor(bp, marker.position)
    if not x then
        return nil, 'no water near its base'
    end
    local unit = CreateUnitHPR(id, chosen.index, x, y, z, 0, 0, 0)
    if not unit then
        return nil, 'it could not be made'
    end
    broughtCount = broughtCount + 1
    LOG(string.format('MENU BATTLE: showcase: %s brought in for %s at %.0f, %.0f', id, tostring(chosen.brain.Name), x, z))
    return unit
end

-- The unit the showcase brought in last, while it is shown: it goes when the 3D view closes or shows another kind.
local brought = nil

local function TakeBroughtAway()
    if brought and not brought.Dead then
        brought:Destroy()
        LOG('MENU BATTLE: showcase: the unit brought in is gone')
    end
    brought = nil
end

--- The sim callback ScfaBattleShowcase {bp=} (the SimCallbacks.lua hook): answers with a unit of that blueprint.
--- {release=true}: the 3D view closed; a unit brought in for it goes.
function Showcase(data)
    if type(data) == 'table' and data.release then
        TakeBroughtAway()
        return
    end
    -- {near={x, z, r}}: the units around a place (the 3D view finds the one clicked among them; the UI can't list
    -- the armies' units itself, as the watcher has no army).
    if type(data) == 'table' and type(data.near) == 'table' then
        local x, z, r = tonumber(data.near[1]) or 0, tonumber(data.near[2]) or 0, tonumber(data.near[3]) or 50
        r = math.max(5, math.min(400, r))
        local ids = {}
        for _, unit in (GetUnitsInRect(Rect(x - r, z - r, x + r, z + r)) or {}) do
            if not unit.Dead and table.getn(ids) < 300 then
                table.insert(ids, unit:GetEntityId())
            end
        end
        Sync.ScfaBattleShowcase = { near = ids }
        return
    end
    local id = type(data) == 'table' and type(data.bp) == 'string' and string.lower(data.bp) or ''
    local bp = id ~= '' and __blueprints[id]
    if not bp then
        Sync.ScfaBattleShowcase = { bp = id, none = 'not in this game' }
        return
    end
    if brought and (brought.Dead or UnitIdOf(brought) ~= id) then
        TakeBroughtAway()
    end
    local unit = LiveOne(id)
    local how = 'live'
    local why = nil
    if not unit then
        unit, why = BringIn(id, bp)
        how = 'brought'
        brought = unit
    elseif unit == brought then
        how = 'brought'
    end
    if not unit then
        Sync.ScfaBattleShowcase = { bp = id, none = why or 'none' }
        return
    end
    local position = unit:GetPosition()
    Sync.ScfaBattleShowcase = { bp = id, id = unit:GetEntityId(), how = how, army = unit:GetArmy(),
        x = position[1], y = position[2], z = position[3] }
end

-- ===============================================================================================================
-- Built-in 2-Scene AI Bot Performance Benchmark (SimCallback ScfaBenchmark { mode = 'normal' | 'heavy' | 'cleanup' })
-- Spawns live opposing AI armies (Normal: ~90 T1/T2 combined-arms; Heavy: ~240+ T3/air/naval + 4 Experimentals)
-- fighting actively across the map center so real GPU & CPU workloads can be measured for Auto-60 FPS calibration.
-- ===============================================================================================================
local benchUnits = {}

local function ClearBenchUnits()
    for _, u in benchUnits do
        if u and not u.Dead then
            pcall(function() u:Destroy() end)
        end
    end
    benchUnits = {}
end

local function BenchTeams()
    local a, b = nil, nil
    for index, brain in ArmyBrains do
        if not Watcher(brain) and not ArmyIsCivilian(index) and not brain:IsDefeated() then
            if not a then
                a = index
            elseif IsEnemy(a, index) then
                b = index
                break
            end
        end
    end
    return a, b
end

local function IsDry(x, z)
    return x > 16 and z > 16 and x < mapSize[1] - 16 and z < mapSize[2] - 16
        and GetTerrainHeight(x, z) >= GetSurfaceHeight(x, z) - 0.15
end

local function IsDeepWater(x, z)
    return x > 24 and z > 24 and x < mapSize[1] - 24 and z < mapSize[2] - 24
        and GetSurfaceHeight(x, z) > GetTerrainHeight(x, z) + 3.0
end

local function FindBenchCenter()
    local cx, cz = mapSize[1] * 0.5, mapSize[2] * 0.5
    if IsDry(cx, cz) then
        return cx, GetTerrainHeight(cx, cz), cz
    end
    for r = 12, 220, 12 do
        for i = 0, 15 do
            local ang = i * (6.2832 / 16)
            local x, z = cx + math.cos(ang) * r, cz + math.sin(ang) * r
            if IsDry(x, z) then
                return x, GetTerrainHeight(x, z), z
            end
        end
    end
    return cx, GetTerrainHeight(cx, cz), cz
end

local function FindNearbyWater(cx, cz, dirX, dirZ)
    for r = 40, 260, 14 do
        for a = -3, 3 do
            local base = math.atan2(dirZ, dirX) + a * 0.28
            local x, z = cx + math.cos(base) * r, cz + math.sin(base) * r
            if IsDeepWater(x, z) then
                return x, GetSurfaceHeight(x, z), z
            end
        end
    end
    return nil
end

local function SpawnBenchGroup(armyIndex, specs, baseX, baseZ, targetX, targetZ, spread, isAir, isNaval)
    local made = {}
    local idx = 0
    for _, spec in specs do
        local bpId = spec[1]
        local count = spec[2]
        if __blueprints[bpId] then
            for n = 1, count do
                idx = idx + 1
                local col = math.mod(idx - 1, 8) - 3.5
                local row = math.floor((idx - 1) / 8) - 2
                local x = math.max(16, math.min(mapSize[1] - 16, baseX + col * spread))
                local z = math.max(16, math.min(mapSize[2] - 16, baseZ + row * spread))
                local y
                if isNaval then
                    y = GetSurfaceHeight(x, z)
                elseif isAir then
                    y = math.max(GetTerrainHeight(x, z), GetSurfaceHeight(x, z)) + 16
                else
                    y = GetTerrainHeight(x, z)
                end
                local ok, u = pcall(CreateUnitHPR, bpId, armyIndex, x, y, z, 0, 0, 0)
                if ok and u then
                    table.insert(benchUnits, u)
                    table.insert(made, u)
                end
            end
        end
    end
    if table.getn(made) > 0 then
        local ty = math.max(GetTerrainHeight(targetX, targetZ), GetSurfaceHeight(targetX, targetZ))
        pcall(IssueAggressiveMove, made, { targetX, ty, targetZ })
    end
    return table.getn(made)
end

function Benchmark(data)
    local mode = type(data) == 'table' and data.mode or 'cleanup'
    if mode == 'cleanup' then
        ClearBenchUnits()
        Sync.ScfaBenchmark = { phase = 'cleanup', units = 0 }
        LOG('MENU BATTLE: benchmark cleaned up')
        return
    end

    ClearBenchUnits()
    local armyA, armyB = BenchTeams()
    if not armyA or not armyB then
        Sync.ScfaBenchmark = { phase = mode, error = 'no opposing AI armies' }
        return
    end

    local cx, cy, cz = FindBenchCenter()
    -- Seton's Clutch central bridge runs roughly SW-NE; spawn two opposing battle lines 46 map units apart
    local ax, az = cx - 34, cz - 26
    local bx, bz = cx + 34, cz + 26
    local spawned = 0

    if mode == 'normal' then
        -- Scene 1 (Normal): ~92 mid-game T1/T2 tanks, shields, flak, gunships & interceptors clashing
        local landA = {
            { 'uel0201', 12 }, { 'uel0202', 10 }, { 'uel0205', 4 }, { 'uel0307', 4 }, { 'uel0103', 4 },
        }
        local landB = {
            { 'ual0201', 12 }, { 'ual0202', 10 }, { 'ual0205', 4 }, { 'ual0307', 4 }, { 'ual0103', 4 },
        }
        local airA = { { 'uea0203', 6 }, { 'uea0102', 6 } }
        local airB = { { 'uaa0203', 6 }, { 'uaa0102', 6 } }
        spawned = spawned + SpawnBenchGroup(armyA, landA, ax, az, bx, bz, 3.2, false, false)
        spawned = spawned + SpawnBenchGroup(armyB, landB, bx, bz, ax, az, 3.2, false, false)
        spawned = spawned + SpawnBenchGroup(armyA, airA, ax - 14, az - 14, cx, cz, 4.5, true, false)
        spawned = spawned + SpawnBenchGroup(armyB, airB, bx + 14, bz + 14, cx, cz, 4.5, true, false)
    elseif mode == 'heavy' then
        -- Scene 2 (Heavy): ~230+ late-game T3 siege bots, artillery, air fleets, naval ships + 4 Experimentals!
        local landA = {
            { 'uel0303', 28 }, { 'uel0202', 20 }, { 'uel0304', 8 }, { 'uel0307', 8 }, { 'delk002', 6 },
        }
        local landB = {
            { 'url0303', 28 }, { 'ual0303', 20 }, { 'ual0304', 8 }, { 'ual0307', 8 }, { 'drlk001', 6 },
        }
        local expA = { { 'uel0401', 1 }, { 'ual0401', 1 } } -- Fatboy + Galactic Colossus
        local expB = { { 'url0402', 1 }, { 'xsl0401', 1 } } -- Monkeylord + Ythotha
        local airA = { { 'uea0303', 18 }, { 'uea0305', 10 }, { 'uea0304', 4 } }
        local airB = { { 'ura0303', 18 }, { 'ura0203', 10 }, { 'ura0401', 1 } } -- + Soul Ripper!
        spawned = spawned + SpawnBenchGroup(armyA, landA, ax - 6, az - 6, bx, bz, 3.4, false, false)
        spawned = spawned + SpawnBenchGroup(armyB, landB, bx + 6, bz + 6, ax, az, 3.4, false, false)
        spawned = spawned + SpawnBenchGroup(armyA, expA, ax + 10, az + 8, bx, bz, 12.0, false, false)
        spawned = spawned + SpawnBenchGroup(armyB, expB, bx - 10, bz - 8, ax, az, 12.0, false, false)
        spawned = spawned + SpawnBenchGroup(armyA, airA, ax - 20, az - 18, cx, cz, 5.0, true, false)
        spawned = spawned + SpawnBenchGroup(armyB, airB, bx + 20, bz + 18, cx, cz, 5.0, true, false)

        -- Add naval clash on flanking water if deep water exists nearby (Seton's Clutch NW/SE seas!)
        local wxA, _, wzA = FindNearbyWater(cx, cz, -1, 1)
        local wxB, _, wzB = FindNearbyWater(cx, cz, 1, -1)
        if wxA and wxB then
            local seaA = { { 'ues0201', 5 }, { 'ues0202', 4 }, { 'ues0302', 2 } }
            local seaB = { { 'urs0201', 5 }, { 'urs0202', 4 }, { 'urs0302', 2 } }
            spawned = spawned + SpawnBenchGroup(armyA, seaA, wxA, wzA, wxB, wzB, 9.0, false, true)
            spawned = spawned + SpawnBenchGroup(armyB, seaB, wxB, wzB, wxA, wzA, 9.0, false, true)
        end
    end

    LOG(string.format('MENU BATTLE: benchmark %s spawned %d live bot units at %.0f, %.0f', mode, spawned, cx, cz))
    Sync.ScfaBenchmark = { phase = mode, x = cx, y = cy, z = cz, units = spawned }
end

local function Spawns()
    local list = {}
    for index, brain in ArmyBrains do
        if not Watcher(brain) and not ArmyIsCivilian(index) then
            local marker = ScenarioUtils.GetMarker(brain.Name)
            if marker and marker.position then
                table.insert(list, { x = marker.position[1], y = marker.position[2], z = marker.position[3],
                    army = brain.Name })
            end
        end
    end
    return list
end

function Run(options)
    local size = ScenarioInfo.size or { 512, 512 }
    mapSize = size
    SetFocusArmy(-1)
    Sync.ScfaBattleSpawns = Spawns()
    WaitTicks(2)
    -- The watcher's commander goes once its warp-in is over (the commander's own script runs on it until then).
    ForkThread(function()
        WaitSeconds(7)
        for _, brain in ArmyBrains do
            if Watcher(brain) then
                for _, unit in (brain:GetListOfUnits(categories.ALLUNITS, false) or {}) do
                    if not unit.Dead then
                        unit:Destroy()
                    end
                end
            end
        end
    end)
    LOG('MENU BATTLE: running, ' .. table.getn(ArmyBrains) .. ' armies on ' .. tostring(ScenarioInfo.name))
    local empty = {}
    local since = 0
    while true do
        WaitSeconds(1)
        since = since + 1
        for index, brain in ArmyBrains do
            if not Watcher(brain) and not ArmyIsCivilian(index) then
                local count = table.getn(brain:GetListOfUnits(categories.ALLUNITS - categories.WALL, false) or {})
                if count == 0 then
                    empty[index] = (empty[index] or 0) + 1
                    if empty[index] >= kRespawnSeconds then
                        empty[index] = 0
                        Respawn(brain, index)
                    end
                else
                    empty[index] = 0
                end
            end
        end
        if since >= kFocusSeconds then
            since = 0
            local spot = Busiest(size)
            if spot then
                Sync.ScfaBattleFocus = spot
            end
        end
    end
end
