sub Main(args as Dynamic)
    screen = CreateObject("roSGScreen")
    port = CreateObject("roMessagePort")
    screen.SetMessagePort(port)
    listener = CreateObject("roStreamSocket")
    listener.SetMessagePort(port)
    address = CreateObject("roSocketAddress")
    address.SetAddress("0.0.0.0:8767")
    if not listener.SetAddress(address) then
        print "PixelStream control listener failed to bind port 8767"
    else
        listener.NotifyReadable(true)
        if not listener.Listen(4) then
            print "PixelStream control listener failed to listen on port 8767"
        else
            print "PixelStream control listener ready on port 8767"
        end if
    end if

    input = CreateObject("roInput")
    input.SetMessagePort(port)
    scene = screen.CreateScene("MainScene")
    scene.launchArgs = SafeLaunchArgs(args)
    scene.launchSequence = 1
    scene.observeField("controlReply", port)
    screen.Show()

    connections = {}
    candidateID = invalid
    sessionSocketID = invalid
    sessionID = ""
    awaitingStart = false
    approvalTimer = CreateObject("roTimespan")
    while true
        msg = wait(1000, port)
        if type(msg) = "roSGScreenEvent" and msg.isScreenClosed() then
            listener.Close()
            for each key in connections
                connections[key].socket.Close()
            end for
            return
        end if
        if type(msg) = "roInputEvent" and msg.IsInput() then
            inputArgs = msg.GetInfo()
            if type(inputArgs) = "roAssociativeArray" then
                DebugLaunchArgs(inputArgs)
                scene.launchArgs = inputArgs
                scene.launchSequence = scene.launchSequence + 1
            end if
        end if
        if type(msg) = "roSGNodeEvent" and msg.GetField() = "controlReply" then
            reply = msg.GetData()
            if type(reply) = "roAssociativeArray" and reply.DoesExist("type") then
                kind = reply.type
                replySession = ""
                if reply.DoesExist("session") then replySession = reply.session
                if replySession = sessionID and sessionSocketID <> invalid then
                    connection = connections[sessionSocketID.ToStr()]
                    if kind = "APPROVED" or kind = "DECLINED" or kind = "ERROR" or kind = "BUSY" then
                        reason = ""
                        if reply.DoesExist("reason") then reason = reply.reason
                        SendControl(connection.socket, kind, sessionID, reason, "")
                        print "PixelStream control: receiver decision=" + kind
                        if kind <> "APPROVED" then
                            connection.socket.Close()
                            connections.Delete(sessionSocketID.ToStr())
                            scene.controlIn = { type: "DISCONNECT", session: sessionID }
                            sessionSocketID = invalid
                            candidateID = invalid
                            sessionID = ""
                            awaitingStart = false
                        end if
                    else if kind = "STARTED" then
                        SendControl(connection.socket, "STARTED", sessionID, "", "")
                        awaitingStart = false
                        print "PixelStream control: stream handoff acknowledged"
                    else if kind = "STOP" then
                        SendControl(connection.socket, "STOP", sessionID, "", "")
                        scene.controlIn = { type: "DISCONNECT", session: sessionID }
                        sessionSocketID = invalid
                        candidateID = invalid
                        sessionID = ""
                        awaitingStart = false
                    end if
                end if
            end if
        end if

        if type(msg) = "roSocketEvent" then
            changedID = msg.GetSocketID()
            if changedID = listener.GetID() and listener.IsReadable() then
                accepted = listener.Accept()
                if accepted <> invalid then
                    accepted.SetMessagePort(port)
                    accepted.NotifyReadable(true)
                    key = accepted.GetID().ToStr()
                    connections[key] = { socket: accepted, buffer: "", probe: false }
                    print "PixelStream control: TCP client accepted"
                end if
            else
                key = changedID.ToStr()
                if connections.DoesExist(key) then
                    entry = connections[key]
                    if entry.socket.IsReadable() then
                        received = entry.socket.ReceiveStr(4096)
                        if received = "" then
                            CloseControlConnection(connections, key, changedID, scene, sessionSocketID, candidateID, sessionID)
                            if sessionSocketID = changedID then
                                sessionSocketID = invalid
                                candidateID = invalid
                                sessionID = ""
                            end if
                        else if Len(entry.buffer) + Len(received) > 8192 then
                            print "PixelStream control: oversized input closed"
                            entry.socket.Close()
                            connections.Delete(key)
                        else
                            entry.buffer = entry.buffer + received
                            newline = Instr(1, entry.buffer, Chr(10))
                            while newline > 0
                                line = Left(entry.buffer, newline - 1)
                                entry.buffer = Mid(entry.buffer, newline + 1)
                                if Len(line) > 0 and Len(line) <= 4096 then
                                    request = ParseJson(line)
                                    if type(request) = "roAssociativeArray" and request.DoesExist("v") and request.v = 1 then
                                        requestType = ""
                                        if request.DoesExist("type") then requestType = request.type
                                        if requestType = "HELLO" and request.DoesExist("service") and request.service = "pixelstream" then
                                            probe = false
                                            if request.DoesExist("probe") then probe = request.probe = true
                                            entry.probe = probe
                                            SendReady(entry.socket)
                                            print "PixelStream control: readiness handshake served"
                                            if probe then
                                                entry.socket.Close()
                                                connections.Delete(key)
                                                exit while
                                            else
                                                candidateID = changedID
                                            end if
                                        else if requestType = "CONNECT" and changedID = candidateID and sessionSocketID = invalid then
                                            requestSession = ""
                                            if request.DoesExist("session") and (type(request.session) = "String" or type(request.session) = "roString") then requestSession = request.session
                                            if IsSafeSessionId(requestSession) then
                                                sessionID = requestSession
                                                sessionSocketID = changedID
                                                approvalTimer.Mark()
                                                awaitingStart = true
                                                scene.controlIn = { type: "CONNECT", session: sessionID }
                                                print "PixelStream control: connection awaiting TV approval"
                                            end if
                                        else if requestType = "CONNECT" and changedID = candidateID and sessionSocketID <> invalid then
                                            busySession = ""
                                            if request.DoesExist("session") then busySession = request.session
                                            SendControl(entry.socket, "BUSY", busySession, "Receiver busy", "")
                                            entry.socket.Close()
                                            connections.Delete(key)
                                            exit while
                                        else if requestType = "STREAM" and changedID = sessionSocketID then
                                            requestSession = ""
                                            streamUrl = ""
                                            if request.DoesExist("session") and (type(request.session) = "String" or type(request.session) = "roString") then requestSession = request.session
                                            if request.DoesExist("url") and (type(request.url) = "String" or type(request.url) = "roString") then streamUrl = request.url
                                            if requestSession = sessionID and Len(streamUrl) <= 2048 and Instr(1, streamUrl, Chr(34)) = 0 then
                                                scene.controlIn = { type: "STREAM", session: sessionID, url: streamUrl }
                                                print "PixelStream control: authenticated stream URL received (redacted)"
                                            end if
                                        else if requestType = "STOP" and changedID = sessionSocketID then
                                            requestSession = ""
                                            if request.DoesExist("session") and (type(request.session) = "String" or type(request.session) = "roString") then requestSession = request.session
                                            if requestSession = sessionID then
                                                scene.controlIn = { type: "STOP", session: sessionID }
                                                print "PixelStream control: Android requested stop"
                                            end if
                                        end if
                                    end if
                                end if
                                newline = Instr(1, entry.buffer, Chr(10))
                            end while
                            if connections.DoesExist(key) then connections[key] = entry
                        end if
                    end if
                end if
            end if
        end if
        if awaitingStart and sessionSocketID <> invalid and approvalTimer.TotalMilliseconds() > 120000 then
            print "PixelStream control: approval/session negotiation timed out"
            key = sessionSocketID.ToStr()
            if connections.DoesExist(key) then
                SendControl(connections[key].socket, "ERROR", sessionID, "Approval timed out", "")
                connections[key].socket.Close()
                connections.Delete(key)
            end if
            scene.controlIn = { type: "DISCONNECT", session: sessionID }
            sessionSocketID = invalid
            candidateID = invalid
            sessionID = ""
            awaitingStart = false
        end if
    end while
end sub

sub SendReady(socket as Object)
    socket.SendStr("{""v"":1,""type"":""READY"",""service"":""pixelstream"",""name"":""PixelStream on Roku"",""controlPort"":8767}" + Chr(10))
end sub

sub SendControl(socket as Dynamic, kind as String, session as String, reason as String, url as String)
    if socket = invalid then return
    encoded = "{""v"":1,""type"":""" + kind + """,""session"":""" + session + """"
    if reason <> "" then encoded = encoded + ",""reason"":""Connection was not accepted"""
    if url <> "" then encoded = encoded + ",""url"":""" + url + """"
    socket.SendStr(encoded + "}" + Chr(10))
end sub

sub CloseControlConnection(connections as Object, key as String, id as Integer, scene as Object, sessionSocketID as Dynamic, candidateID as Dynamic, sessionID as String)
    entry = connections[key]
    if id = sessionSocketID and sessionID <> "" then
        scene.controlIn = { type: "DISCONNECT", session: sessionID }
        print "PixelStream control: peer disconnected"
    end if
    entry.socket.Close()
    connections.Delete(key)
end sub

function IsSafeSessionId(value as String) as Boolean
    if Len(value) <> 36 then return false
    for index = 1 to 36
        character = LCase(Mid(value, index, 1))
        if index = 9 or index = 14 or index = 19 or index = 24 then
            if character <> "-" then return false
        else if Instr(1, "0123456789abcdef", character) = 0 then
            return false
        end if
    end for
    return true
end function

function SafeLaunchArgs(args as Dynamic) as Object
    if type(args) = "roAssociativeArray" then
        DebugLaunchArgs(args)
        return args
    end if
    return {}
end function

' Only print key names; never print launch values, URLs, credentials, or tokens.
sub DebugLaunchArgs(args as Object)
    if not args.DoesExist("dev") or args.dev <> "true" then return
    summary = ""
    for each key in args
        if summary <> "" then summary = summary + ","
        summary = summary + key + "=<redacted>"
    end for
    print "PixelStream development launch args: " + summary
end sub
