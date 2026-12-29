-- Sync language when user toggled RU/EN in Android Setup (/applang ru|us), or auto-select on first launch (/defaultlang).
do
    local ok, err = pcall(function()
        local langFn = rawget(_G, 'language')
        if type(langFn) ~= 'function' then return end
        local hasRu = DiskGetFileInfo and DiskGetFileInfo('/loc/ru/strings_db.lua')
        local hasUs = DiskGetFileInfo and DiskGetFileInfo('/loc/us/strings_db.lua')

        -- Explicit language toggle from Android Setup screen overrides saved profile language once.
        if rawget(_G, 'HasCommandLineArg') and HasCommandLineArg('/applang') then
            local a = GetCommandLineArg('/applang', 1)
            local req = type(a) == 'table' and string.lower(tostring(a[1] or '')) or ''
            if req == 'ru' and hasRu then
                langFn('ru')
                local profile = GetPreference('profile')
                if type(profile) == 'table' and type(profile.profiles) == 'table' then
                    for _, p in profile.profiles do
                        if type(p) == 'table' and type(p.options) == 'table' then
                            p.options.selectedlanguage = 'ru'
                        end
                    end
                    SetPreference('profile', profile)
                    SavePreferences()
                end
                return
            elseif (req == 'us' or req == 'en') and hasUs then
                langFn('us')
                local profile = GetPreference('profile')
                if type(profile) == 'table' and type(profile.profiles) == 'table' then
                    for _, p in profile.profiles do
                        if type(p) == 'table' and type(p.options) == 'table' then
                            p.options.selectedlanguage = 'us'
                        end
                    end
                    SetPreference('profile', profile)
                    SavePreferences()
                end
                return
            end
        end

        local profile = GetPreference('profile')
        local hasSavedLang = false
        if type(profile) == 'table' and type(profile.profiles) == 'table' then
            for _, p in profile.profiles do
                if type(p) == 'table' and type(p.options) == 'table'
                    and type(p.options.selectedlanguage) == 'string' and p.options.selectedlanguage ~= '' then
                    hasSavedLang = true
                    break
                end
            end
        end
        if hasSavedLang then return end
        local wantRu = false
        if rawget(_G, 'HasCommandLineArg') and HasCommandLineArg('/defaultlang') then
            local a = GetCommandLineArg('/defaultlang', 1)
            if type(a) == 'table' and string.lower(tostring(a[1] or '')) == 'ru' then
                wantRu = true
            end
        end
        if (wantRu and hasRu) or (hasRu and not hasUs) then
            langFn('ru')
        elseif hasUs then
            langFn('us')
        end
    end)
    if not ok then
        WARN('Auto-language init skipped: ' .. tostring(err))
    end
end

-- Engine hook on /lua/userInit.lua (appended to FAF's file).
--
-- FAF's userInit.lua wraps DiskGetFileInfo with a cache that keeps every answer for the session, "no such file"
-- included. The launcher mounts maps and mods while the game runs (and takes them out again), so a map downloaded
-- after its scenario file was looked up stayed missing until a restart. This keeps the same cache, emptied by
-- DiskForgetFileInfo(), which the engine calls after each mount change; ScfaDisk_FileInfo is the engine's own lookup.

do
    local raw = rawget(_G, 'ScfaDisk_FileInfo')
    if raw then
        local cache = {}

        ---@param file FileName
        ---@return FileInfo | false
        function DiskGetFileInfo(file)
            if type(file) ~= 'string' then error('string expected but got ' .. type(file), 2) end
            local info = cache[file]
            if info == nil then
                info = raw(file) or false
                cache[file] = info
            end
            return info
        end

        function DiskForgetFileInfo()
            cache = {}
        end
    end
end

-- The engine's own preferences were saved as fafre_<name> before 2026-12-08 and are scfa_<name> now: the options,
-- every profile and every profile's options (where the Options screen keeps its values) move theirs once, so a player
-- keeps what they set.
--
-- Issue #572: releases up to 2026.12.003 skipped the profiles' options, so Options > Battle behind the launcher, Update
-- automatically and Reduce motion went back to their defaults. FAF's options logic (GetCurrent) then wrote those
-- defaults under the new names, so a new name holding its default doesn't stop the player's old choice from moving.
do
    -- The options above that FAF's options logic fills in with their default (options.lua).
    local filledDefaults = { scfa_menu_battle = true, scfa_auto_update = true, scfa_reduce_motion = false }

    local function MoveKeys(t, defaults)
        if type(t) ~= 'table' then return false end
        local old = {}
        for k, v in t do
            if type(k) == 'string' and string.sub(k, 1, 6) == 'fafre_' then
                table.insert(old, k)
            end
        end
        for _, k in old do
            local new = 'scfa_' .. string.sub(k, 7)
            if t[new] == nil or (defaults and defaults[new] ~= nil and t[new] == defaults[new]) then
                t[new] = t[k]
            end
            t[k] = nil
        end
        return table.getn(old) > 0
    end
    local options = GetPreference('options')
    if MoveKeys(options) then
        SetPreference('options', options)
    end
    local profile = GetPreference('profile')
    if type(profile) == 'table' and type(profile.profiles) == 'table' then
        local moved = false
        for _, one in profile.profiles do
            moved = MoveKeys(one) or moved
            if type(one) == 'table' then
                moved = MoveKeys(one.options, filledDefaults) or moved
            end
        end
        if moved then
            SetPreference('profile', profile)
        end
    end
end
