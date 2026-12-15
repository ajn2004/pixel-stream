sub init()
    m.player = m.top.findNode("player")
    m.status = m.top.findNode("status")
    m.top.observeField("launchUrl", "onLaunchUrl")
    m.player.observeField("state", "onPlayerState")

    if m.top.launchUrl <> invalid and m.top.launchUrl <> "" then
        play(m.top.launchUrl)
    else
        fallback = ""
        ' A manual fallback may be substituted during packaging by deploy_roku.sh.
        if fallback <> "" then
            play(fallback)
        else
            m.status.text = "No stream URL. Configure PIXELSTREAM_FALLBACK_URL and reinstall."
        end if
    end if
end sub

sub onLaunchUrl()
    if m.top.launchUrl <> invalid and m.top.launchUrl <> "" then play(m.top.launchUrl)
end sub

sub play(url as String)
    if Len(url) > 2048 then return
    if Left(url, 7) <> "http://" and Left(url, 8) <> "https://" then return
    if Instr(1, url, "@") > 0 then return
    if Instr(1, url, " ") > 0 then return
    hostStart = 8
    if Left(url, 8) = "https://" then hostStart = 9
    authority = Mid(url, hostStart)
    slash = Instr(1, authority, "/")
    question = Instr(1, authority, "?")
    hash = Instr(1, authority, "#")
    stopAt = Len(authority) + 1
    if slash > 0 and slash < stopAt then stopAt = slash
    if question > 0 and question < stopAt then stopAt = question
    if hash > 0 and hash < stopAt then stopAt = hash
    if stopAt <= 1 then return
    content = CreateObject("RoSGNode", "ContentNode")
    content.url = url
    content.streamFormat = "hls"
    m.player.content = content
    m.player.control = "play"
    m.status.text = "Connecting to local stream..."
end sub

sub onPlayerState()
    if m.player.state = "playing" then m.status.text = ""
    if m.player.state = "error" then m.status.text = "Playback error. Check stream URL and Roku logs."
end sub
