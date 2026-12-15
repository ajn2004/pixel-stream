sub init()
    m.sessionGeneration = 0
    m.sessionActive = false
    m.approvalPending = false
    m.sessionApproved = false
    m.player = m.top.findNode("player")
    m.status = m.top.findNode("status")
    m.frameA = m.top.findNode("frameA")
    m.frameB = m.top.findNode("frameB")
    info = CreateObject("roDeviceInfo")
    size = info.GetDisplaySize()
    m.screenWidth = Int(size.w)
    m.screenHeight = Int(size.h)
    m.player.width = m.screenWidth
    m.player.height = m.screenHeight
    m.frameA.width = m.screenWidth
    m.frameA.height = m.screenHeight
    m.frameB.width = m.screenWidth
    m.frameB.height = m.screenHeight
    m.frameTimer = m.top.findNode("frameTimer")
    m.top.observeField("controlIn", "onControlInput")
    m.top.observeField("dialog", "onDialogChanged")
    m.frameTimer.observeField("fire", "onFrameTimer")
    m.frameA.observeField("loadStatus", "onFrameLoaded")
    m.frameB.observeField("loadStatus", "onFrameLoaded")
    m.player.observeField("state", "onPlayerState")
    m.top.observeField("launchSequence", "onLaunchRequest")
    m.top.observeField("frameIntervalMs", "onFrameIntervalChanged")
    m.frameIntervalMs = m.top.frameIntervalMs
end sub

sub onControlInput()
    message = m.top.controlIn
    if message = invalid then
        print "PixelStream control: onControlInput type=invalid validation=reject"
        return
    end if
    messageType = type(message)
    kind = "<missing>"
    if messageType = "roAssociativeArray" and message.DoesExist("type") then
        rawKind = message.type
        if type(rawKind) = "String" or type(rawKind) = "roString" then kind = Left(rawKind, 32) else kind = "<non-text>"
    end if
    print "PixelStream control: onControlInput messageType=" + messageType + " kind=" + kind
    if messageType <> "roAssociativeArray" then
        print "PixelStream control: onControlInput validation=reject reason=message-not-associative-array"
        return
    end if
    if not message.DoesExist("type") or not message.DoesExist("session") then
        print "PixelStream control: onControlInput validation=reject reason=missing-field"
        return
    end if
    kind = message.type
    session = message.session
    if (type(kind) <> "String" and type(kind) <> "roString") or (type(session) <> "String" and type(session) <> "roString") or Len(session) > 64 then
        print "PixelStream control: onControlInput validation=reject reason=invalid-type-or-session-length"
        return
    end if
    print "PixelStream control: onControlInput validation=accepted"

    if kind = "CONNECT" then
        if m.approvalPending or m.sessionActive then
            m.top.controlReply = { type: "BUSY", session: session }
            return
        end if
        m.pendingSession = session
        m.approvalPending = true
        m.status.text = "Incoming PixelStream connection"
        m.approvalDialog = CreateObject("roSGNode", "StandardMessageDialog")
        m.approvalDialog.title = "Allow screen mirroring?"
        m.approvalDialog.message = ["An Android device wants to mirror its screen to this Roku."]
        m.approvalDialog.buttons = ["Allow Once", "Decline"]
        m.approvalDialog.observeFieldScoped("buttonSelected", "onApprovalSelected")
        m.top.dialog = m.approvalDialog
        print "PixelStream control: approval dialog shown; Allow Once focused"
        return
    end if

    if session <> m.pendingSession then return
    if kind = "STREAM" and m.sessionApproved then
        if not message.DoesExist("url") then
            print "PixelStream control: authenticated endpoint rejected reason=missing URL"
            m.top.controlReply = { type: "ERROR", session: session, reason: "Invalid stream endpoint: missing URL" }
            return
        end if
        url = message.url
        urlType = type(url)
        if urlType <> "String" and urlType <> "roString" then
            print "PixelStream control: authenticated endpoint rejected reason=URL is not text"
            m.top.controlReply = { type: "ERROR", session: session, reason: "Invalid stream endpoint: URL must be text" }
            return
        end if
        if Len(url) = 0 or Len(url) > 2048 then
            print "PixelStream control: authenticated endpoint rejected reason=URL length"
            m.top.controlReply = { type: "ERROR", session: session, reason: "Invalid stream endpoint: URL length" }
            return
        end if
        if not IsAuthenticatedFramebufferUrl(url) then
            m.top.controlReply = { type: "ERROR", session: session, reason: "Invalid authenticated framebuffer endpoint" }
            return
        end if
        m.sessionActive = true
        m.status.text = "Streaming from Android"
        play(url, "framebuffer")
        m.top.controlReply = { type: "STARTED", session: session }
        print "PixelStream control: accepted authenticated framebuffer handoff"
    else if kind = "STOP" or kind = "DISCONNECT" then
        stopControlledSession(true)
    end if
end sub

sub onApprovalSelected()
    if not m.approvalPending then return
    if m.top.dialog = invalid then return
    if m.approvalDialog = invalid then return
    if not m.top.dialog.isSameNode(m.approvalDialog) then return
    selected = m.approvalDialog.buttonSelected
    print "PixelStream control: approval buttonSelected=" + selected.ToStr()
    decideApproval(selected = 0, true)
end sub

sub onDialogChanged()
    if m.approvalPending and m.top.dialog = invalid then
        print "PixelStream control: approval dialog dismissed without a selection"
        decideApproval(false, false)
    end if
end sub

sub decideApproval(approved as Boolean, dismissDialog as Boolean)
    if not m.approvalPending then return
    session = m.pendingSession
    dialog = m.approvalDialog
    ' Commit state before changing Scene.dialog; that change invokes onDialogChanged.
    m.approvalPending = false
    m.sessionApproved = approved
    if not approved then m.pendingSession = ""
    if approved then
        m.status.text = "Approved — waiting for Android screen capture"
        m.top.controlReply = { type: "APPROVED", session: session }
        print "PixelStream control: connection approved"
    else
        m.status.text = "PixelStream: ready to connect"
        m.top.controlReply = { type: "DECLINED", session: session }
        print "PixelStream control: connection declined"
    end if
    if dialog <> invalid then dialog.unobserveField("buttonSelected")
    if dismissDialog and m.top.dialog <> invalid and dialog <> invalid then
        if m.top.dialog.isSameNode(dialog) then m.top.dialog = invalid
    end if
    m.approvalDialog = invalid
end sub

function IsAuthenticatedFramebufferUrl(url as String) as Boolean
    if Left(url, 7) <> "http://" then
        print "PixelStream control: authenticated endpoint rejected reason=scheme"
        return false
    end if
    if not IsFramebufferUrl(url) then
        print "PixelStream control: authenticated endpoint rejected reason=path"
        return false
    end if
    remainder = Mid(url, 8)
    slash = Instr(1, remainder, "/")
    if slash = 0 then
        print "PixelStream control: authenticated endpoint rejected reason=authority"
        return false
    end if
    authority = Left(remainder, slash - 1)
    if authority = "" or Instr(1, authority, "@") > 0 then
        print "PixelStream control: authenticated endpoint rejected reason=authority"
        return false
    end if
    if Right(authority, 5) <> ":8766" then
        print "PixelStream control: authenticated endpoint rejected reason=port"
        return false
    end if
    host = Left(authority, Len(authority) - 5)
    octetCount = 0
    octet = ""
    for index = 1 to Len(host) + 1
        character = "."
        if index <= Len(host) then character = Mid(host, index, 1)
        if character = "." then
            if octet = "" or Len(octet) > 3 or Val(octet) > 255 then
                print "PixelStream control: authenticated endpoint rejected reason=IPv4"
                return false
            end if
            octetCount = octetCount + 1
            octet = ""
        else if Instr(1, "0123456789", character) > 0 then
            octet = octet + character
        else
            print "PixelStream control: authenticated endpoint rejected reason=IPv4"
            return false
        end if
    end for
    if octetCount <> 4 then
        print "PixelStream control: authenticated endpoint rejected reason=IPv4"
        return false
    end if
    query = Instr(1, url, "?token=")
    if query = 0 then
        print "PixelStream control: authenticated endpoint rejected reason=token presence"
        return false
    end if
    tokenStart = query + Len("?token=")
    token = Mid(url, tokenStart)
    amp = Instr(1, token, "&")
    if amp > 0 then token = Left(token, amp - 1)
    if Len(token) <> 48 then
        print "PixelStream control: authenticated endpoint rejected reason=token length"
        return false
    end if
    for index = 1 to Len(token)
        character = LCase(Mid(token, index, 1))
        if Instr(1, "0123456789abcdef", character) = 0 then
            print "PixelStream control: authenticated endpoint rejected reason=token encoding"
            return false
        end if
    end for
    print "PixelStream control: authenticated endpoint validation=accepted"
    return true
end function

sub stopControlledSession(disconnected as Boolean)
    if m.approvalPending then
        m.approvalPending = false
        m.sessionApproved = false
        m.pendingSession = ""
        if m.approvalDialog <> invalid then m.approvalDialog.unobserveField("buttonSelected")
        m.approvalDialog = invalid
        m.top.dialog = invalid
    end if
    m.frameTimer.control = "stop"
    m.player.control = "stop"
    m.frameOutstanding = false
    m.frameBase = ""
    m.frameA.uri = ""
    m.frameB.uri = ""
    m.frameA.visible = false
    m.frameB.visible = false
    m.player.visible = false
    m.sessionActive = false
    m.sessionApproved = false
    m.approvalPending = false
    if not disconnected then m.top.controlReply = { type: "STOP", session: m.pendingSession }
    m.pendingSession = ""
    m.status.text = "PixelStream: ready to connect"
    print "PixelStream control: session stopped"
end sub

sub onLaunchRequest()
    resetPlayback()
    m.debugFrame = false
    if m.top.launchArgs <> invalid and m.top.launchArgs.DoesExist("dev") then
        m.debugFrame = m.top.launchArgs.dev = "true"
    end if
    m.verboseFrame = false
    m.performanceOverlay = false
    if m.top.launchArgs <> invalid then
        if m.top.launchArgs.DoesExist("verboseLogs") then m.verboseFrame = m.top.launchArgs.verboseLogs = "true"
        if m.top.launchArgs.DoesExist("perf") then m.performanceOverlay = m.top.launchArgs.perf = "true"
    end if
    result = ResolveLaunch(m.top.launchArgs)
    if result.error <> "" then
        m.status.text = result.error
        print "PixelStream launch diagnostic: " + result.error
        return
    end if
    if result.mode = "none" then
        m.status.text = "PixelStream: ready to connect"
        return
    end if
    print "PixelStream validated stream URL: " + RedactFrameUri(result.url)
    print "PixelStream selected playback mode: " + result.mode
    play(result.url, result.mode)
end sub

sub resetPlayback()
    m.sessionGeneration = m.sessionGeneration + 1
    m.frameTimer.control = "stop"
    m.frameOutstanding = false
    m.frameRetries = 0
    m.player.control = "stop"
    m.frameA.uri = ""
    m.frameB.uri = ""
    m.frameA.visible = false
    m.frameB.visible = false
    m.player.visible = false
    m.status.text = "PixelStream: waiting for a stream URL"
end sub

function ResolveLaunch(args as Dynamic) as Object
    result = { url: "", mode: "", error: "" }
    candidate = ""
    hasCandidate = false
    if args <> invalid then
        for each key in ["url", "streamUrl", "contentId"]
            if args.DoesExist(key) then
                value = args[key]
                if value <> invalid then
                    if type(value) <> "String" and type(value) <> "roString" then
                        candidate = value
                        hasCandidate = true
                        exit for
                    else if value <> "" then
                        candidate = value
                        hasCandidate = true
                        exit for
                    end if
                end if
            end if
        end for
    end if
    if not hasCandidate then
        fallback = ""
        ' Packaged fallbacks are development-only and require an explicit dev launch.
        ' deploy_roku.sh may replace the empty literal above during packaging.
        if args = invalid or not args.DoesExist("dev") or args.dev <> "true" then fallback = ""
        candidate = fallback
    end if
    if candidate = "" and not hasCandidate then
        result.mode = "none"
        return result
    end if

    result.error = ValidateStreamUrl(candidate)
    if result.error <> "" then return result
    result.url = candidate

    explicitMode = ""
    if args <> invalid and args.DoesExist("mode") then
        explicitMode = args.mode
        if type(explicitMode) <> "String" and type(explicitMode) <> "roString" then
            result.error = "Unsupported playback mode. Use hls or framebuffer."
            return result
        end if
    end if
    if explicitMode <> "" then
        if explicitMode <> "hls" and explicitMode <> "framebuffer" then
            result.error = "Unsupported playback mode. Use hls or framebuffer."
            return result
        end if
        result.mode = explicitMode
    else if IsFramebufferUrl(candidate) then
        result.mode = "framebuffer"
    else
        result.mode = "hls"
    end if
    return result
end function

function ValidateStreamUrl(url as Dynamic) as String
    if type(url) <> "String" and type(url) <> "roString" then
        return "Invalid stream URL: expected a text HTTP(S) URL."
    end if
    if Len(url) = 0 or Len(url) > 2048 then
        return "Invalid stream URL: it must contain 1 to 2048 characters."
    end if
    if Left(url, 7) <> "http://" and Left(url, 8) <> "https://" then
        return "Invalid stream URL: only http:// and https:// are supported."
    end if
    if Instr(1, url, " ") > 0 or Instr(1, url, Chr(9)) > 0 or Instr(1, url, Chr(10)) > 0 or Instr(1, url, Chr(13)) > 0 then
        return "Invalid stream URL: whitespace is not allowed."
    end if
    hostStart = 8
    if Left(url, 8) = "https://" then hostStart = 9
    remainder = Mid(url, hostStart)
    stopAt = Len(remainder) + 1
    for each delimiter in ["/", "?", "#"]
        position = Instr(1, remainder, delimiter)
        if position > 0 and position < stopAt then stopAt = position
    end for
    authority = Left(remainder, stopAt - 1)
    if authority = "" or Instr(1, authority, "@") > 0 then
        return "Invalid stream URL: a hostname is required; embedded credentials are not allowed."
    end if
    return ""
end function

function IsFramebufferUrl(url as String) as Boolean
    hostStart = 8
    if Left(url, 8) = "https://" then hostStart = 9
    remainder = Mid(url, hostStart)
    slash = Instr(1, remainder, "/")
    if slash = 0 then return false
    path = Mid(remainder, slash)
    query = Instr(1, path, "?")
    hash = Instr(1, path, "#")
    stopAt = Len(path) + 1
    if query > 0 and query < stopAt then stopAt = query
    if hash > 0 and hash < stopAt then stopAt = hash
    path = Left(path, stopAt - 1)
    return Right(path, Len("/frame.jpg")) = "/frame.jpg"
end function

sub play(url as String, mode as String)
    if mode = "framebuffer" then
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
    m.status.text = "Connecting to local HLS stream..."
end sub

sub startFramebuffer(url as String)
    m.player.control = "stop"
    m.player.visible = false
    m.frameA.visible = false
    m.frameB.visible = false
    m.frameBase = url
    m.frameSeq = 0
    m.frameRetries = 0
    m.frameDisplayed = 0
    m.frameOutstanding = false
    m.frameStarted = CreateObject("roTimespan")
    m.frameStarted.Mark()
    m.frameLoadTimes = []
    m.frameLoadCount = 0
    m.status.text = "Connecting to framebuffer..."
    requestFrame()
end sub

sub requestFrame()
    if m.frameOutstanding then return
    m.frameSeq = m.frameSeq + 1
    m.frameTarget = m.frameA
    m.frameTargetIsA = not m.frameA.visible
    if not m.frameTargetIsA then m.frameTarget = m.frameB
    m.frameOutstanding = true
    m.frameRequestStarted = CreateObject("roTimespan")
    m.frameRequestStarted.Mark()
    requestUrl = m.frameBase
    fragment = ""
    hash = Instr(1, requestUrl, "#")
    if hash > 0 then
        fragment = Mid(requestUrl, hash)
        requestUrl = Left(requestUrl, hash - 1)
    end if
    separator = "?"
    if Instr(1, requestUrl, "?") > 0 then separator = "&"
    if Right(requestUrl, 1) = "?" or Right(requestUrl, 1) = "&" then separator = ""
    requestUrl = requestUrl + separator + "seq=" + m.frameSeq.ToStr() + fragment
    if m.verboseFrame then print "PixelStream Poster request: " + RedactFrameUri(requestUrl) + " sequence=" + m.frameSeq.ToStr()
    m.frameTarget.uri = requestUrl
end sub

sub onFrameLoaded()
    if not m.frameOutstanding then return
    if m.verboseFrame then print "PixelStream Poster loadStatus=" + m.frameTarget.loadStatus + " uri=" + RedactFrameUri(m.frameTarget.uri) + " sequence=" + m.frameSeq.ToStr()
    if m.frameTarget.loadStatus = "ready" then
        m.frameA.visible = m.frameTargetIsA
        m.frameB.visible = not m.frameTargetIsA
        m.frameOutstanding = false
        m.frameRetries = 0
        m.frameDisplayed = m.frameDisplayed + 1
        loadMs = m.frameRequestStarted.TotalMilliseconds()
        m.frameLoadTimes.Push(loadMs)
        if m.frameLoadTimes.Count() > 120 then m.frameLoadTimes.Delete(0)
        m.frameLoadCount = m.frameLoadCount + 1
        elapsed = m.frameStarted.TotalMilliseconds()
        if elapsed > 0 and m.performanceOverlay then
            sortedLoads = m.frameLoadTimes.Clone()
            sortedLoads.Sort()
            medianMs = sortedLoads[Int((sortedLoads.Count() - 1) * 0.50)]
            p95Ms = sortedLoads[Int((sortedLoads.Count() - 1) * 0.95)]
            fps = Int(m.frameLoadCount * 1000 / elapsed)
            m.status.text = "Poster " + StrI(fps) + " FPS; load median/p95 " + StrI(medianMs) + "/" + StrI(p95Ms) + " ms"
        end if
        if not m.performanceOverlay then m.status.text = ""
        if m.frameIntervalMs = 0 then
            requestFrame()
        else
            m.frameTimer.duration = m.frameIntervalMs / 1000.0
            m.frameTimer.control = "start"
        end if
    else if m.frameTarget.loadStatus = "failed" then
        m.frameOutstanding = false
        m.frameRetries = m.frameRetries + 1
        if m.frameRetries <= 3 then
            m.frameTimer.duration = 0.5 * m.frameRetries
            m.status.text = "Framebuffer unavailable; reconnecting..."
            m.frameTimer.control = "start"
        else
            m.status.text = "PixelStream: waiting for a stream URL"
            m.frameBase = ""
        end if
    end if
end sub

function RedactFrameUri(uri as String) as String
    query = Instr(1, uri, "?")
    if query = 0 then return uri
    return Left(uri, query) + "<redacted>"
end function

sub onFrameTimer()
    if m.frameBase = "" then return
    requestFrame()
end sub

sub onFrameIntervalChanged()
    m.frameIntervalMs = m.top.frameIntervalMs
end sub

function onKeyEvent(key as String, press as Boolean) as Boolean
    if press and key = "back" and m.approvalPending then
        print "PixelStream control: approval cancelled with Back"
        decideApproval(false, true)
        return true
    end if
    if press and (key = "back" or key = "home") then
        if m.sessionActive then
            stopControlledSession(false)
            if key = "back" then return true
        end if
        m.frameTimer.control = "stop"
        m.player.control = "stop"
        m.frameOutstanding = false
        return false
    end if
    return false
end function

sub onPlayerState()
    if m.player.state = "playing" then m.status.text = ""
    if m.player.state = "error" then m.status.text = "HLS playback error. Check the URL, server, and Roku logs."
end sub
