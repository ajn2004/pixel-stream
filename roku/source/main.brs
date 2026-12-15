sub Main(args as Dynamic)
    screen = CreateObject("roSGScreen")
    port = CreateObject("roMessagePort")
    screen.SetMessagePort(port)
    scene = screen.CreateScene("MainScene")
    screen.Show()
    if args <> invalid and args.DoesExist("mode") and args.mode = "framebuffer" then
        scene.playbackMode = "framebuffer"
    end if
    if args <> invalid and args.DoesExist("frameIntervalMs") then
        interval = args.frameIntervalMs
        if type(interval) = "String" then interval = interval.ToInt()
        if type(interval) = "Integer" and interval >= 0 and interval <= 2000 then
            scene.frameIntervalMs = interval
        end if
    end if
    scene.launchUrl = ValidatedLaunchUrl(args)

    while true
        msg = wait(0, port)
        if type(msg) = "roSGScreenEvent" and msg.isScreenClosed() then
            return
        end if
    end while
end sub

function ValidatedLaunchUrl(args as Dynamic) as String
    candidate = ""
    if args <> invalid and args.DoesExist("url") then candidate = args.url
    if args <> invalid and args.DoesExist("streamUrl") then candidate = args.streamUrl
    if type(candidate) <> "String" and type(candidate) <> "roString" then return ""
    if Len(candidate) > 2048 then return ""
    if Left(candidate, 7) <> "http://" and Left(candidate, 8) <> "https://" then return ""
    if Instr(1, candidate, "@") > 0 then return ""
    if Instr(1, candidate, " ") > 0 or Instr(1, candidate, Chr(9)) > 0 then return ""
    hostStart = 8
    if Left(candidate, 8) = "https://" then hostStart = 9
    authority = Mid(candidate, hostStart)
    slash = Instr(1, authority, "/")
    question = Instr(1, authority, "?")
    hash = Instr(1, authority, "#")
    stopAt = Len(authority) + 1
    if slash > 0 and slash < stopAt then stopAt = slash
    if question > 0 and question < stopAt then stopAt = question
    if hash > 0 and hash < stopAt then stopAt = hash
    if stopAt <= 1 then return ""
    return candidate
end function
