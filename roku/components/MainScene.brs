sub init()
    m.player = m.top.findNode("player")
    m.status = m.top.findNode("status")
    m.top.observeField("launchUrl", "onLaunchUrl")
    m.player.observeField("state", "onPlayerState")
    m.frameA = m.top.findNode("frameA")
    m.frameB = m.top.findNode("frameB")
    m.frameTimer = m.top.findNode("frameTimer")
    m.frameTimer.observeField("fire", "onFrameTimer")
    m.frameA.observeField("loadStatus", "onFrameLoaded")
    m.frameB.observeField("loadStatus", "onFrameLoaded")
    m.top.observeField("playbackMode", "onLaunchUrl")
    m.top.observeField("frameIntervalMs", "onFrameIntervalChanged")
    m.frameIntervalMs = m.top.frameIntervalMs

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
    if m.top.playbackMode = "framebuffer" then
        startFramebuffer(url)
        return
    end if
    m.player.visible = true
    m.frameA.visible = false
    m.frameB.visible = false
    content = CreateObject("RoSGNode", "ContentNode")
    content.url = url
    content.streamFormat = "hls"
    m.player.content = content
    m.player.control = "play"
    m.status.text = "Connecting to local stream..."
end sub

sub startFramebuffer(url as String)
    if Right(url, 9) <> "/frame.jpg" then return
    m.player.control = "stop"
    m.player.visible = false
    m.frameA.visible = false
    m.frameB.visible = false
    m.frameBase = url
    m.frameSeq = 0
    m.frameDisplayed = 0
    m.frameOutstanding = false
    m.frameStarted = CreateObject("roTimespan")
    m.frameStarted.Mark()
    m.status.text = "Connecting to framebuffer..."
    requestFrame()
end sub

sub requestFrame()
    if m.frameOutstanding then return
    m.frameSeq = m.frameSeq + 1
    m.frameTarget = m.frameA
    if m.frameA.visible then m.frameTarget = m.frameB
    m.frameOutstanding = true
    m.frameTarget.uri = m.frameBase + "?seq=" + StrI(m.frameSeq)
end sub

sub onFrameLoaded()
    if not m.frameOutstanding then return
    if m.frameTarget.loadStatus = "ready" then
        m.frameA.visible = (m.frameTarget = m.frameA)
        m.frameB.visible = (m.frameTarget = m.frameB)
        m.frameOutstanding = false
        m.frameDisplayed = m.frameDisplayed + 1
        elapsed = m.frameStarted.TotalMilliseconds()
        if elapsed > 0 then
            fps = Int(m.frameDisplayed * 1000 / elapsed)
            m.status.text = "Framebuffer " + StrI(fps) + " FPS; ~16 MB texture buffers"
        end if
        if m.frameIntervalMs = 0 then
            requestFrame()
        else
            m.frameTimer.duration = m.frameIntervalMs / 1000.0
            m.frameTimer.control = "start"
        end if
    else if m.frameTarget.loadStatus = "failed" then
        m.frameOutstanding = false
        m.frameTimer.duration = 0.5
        m.status.text = "Framebuffer unavailable; retrying..."
        m.frameTimer.control = "start"
    end if
end sub

sub onFrameTimer()
    requestFrame()
end sub

sub onFrameIntervalChanged()
    m.frameIntervalMs = m.top.frameIntervalMs
end sub

function onKeyEvent(key as String, press as Boolean) as Boolean
    if press and (key = "back" or key = "home") then
        m.frameTimer.control = "stop"
        m.player.control = "stop"
        m.frameOutstanding = false
        return false
    end if
    return false
end function

sub onPlayerState()
    if m.player.state = "playing" then m.status.text = ""
    if m.player.state = "error" then m.status.text = "Playback error. Check stream URL and Roku logs."
end sub
