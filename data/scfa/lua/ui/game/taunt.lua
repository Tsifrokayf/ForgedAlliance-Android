-- Engine hook (data/scfa, mounted at /scfa): appended to FAF's /lua/ui/game/taunt.lua.
--
-- Remastered UI look (Options > Interface): a taunt's chat line is marked as one (Type 'Taunt'), so the chat draws it
-- as the design does (social.js chat()): "taunt" where "to all" stands and the commander's words in gold, "Hall: ..."
-- for FAF's "[Hall]: ...". Who may taunt, the voice and its pause are FAF's.
do
    local env = getfenv(1)
    local Remaster = import('/scfa/modules/lua/ui/remaster/remaster.lua')

    -- Runs `call` with the chat's OnReceive marking what it is given as a taunt.
    local function Marked(call)
        local okc, Controller = pcall(import, '/lua/ui/game/chat/ChatController.lua')
        if not okc or not Controller or not Controller.OnReceive then
            call()
            return
        end
        local onReceive = Controller.OnReceive
        Controller.OnReceive = function(sender, msg)
            if type(msg) == 'table' and type(msg.text) == 'string' then
                msg.Type = 'Taunt'
                msg.text = string.gsub(msg.text, '^%[(.-)%]:', '%1:')
            end
            return onReceive(sender, msg)
        end
        local ok, why = pcall(call)
        Controller.OnReceive = onReceive
        if not ok then
            WARN('taunt: ' .. tostring(why))
        end
    end

    local fafRecieveTaunt = rawget(env, 'RecieveTaunt')
    if fafRecieveTaunt then
        RecieveTaunt = function(sender, msg)
            if not Remaster.Enabled() then
                return fafRecieveTaunt(sender, msg)
            end
            Marked(function() fafRecieveTaunt(sender, msg) end)
        end
    end

    local fafRecieveAITaunt = rawget(env, 'RecieveAITaunt')
    if fafRecieveAITaunt then
        function RecieveAITaunt(sender, msg)
            if not Remaster.Enabled() then
                return fafRecieveAITaunt(sender, msg)
            end
            Marked(function() fafRecieveAITaunt(sender, msg) end)
        end
    end
end
