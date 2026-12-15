sub Main(args as Dynamic)
    screen = CreateObject("roSGScreen")
    port = CreateObject("roMessagePort")
    screen.SetMessagePort(port)
    input = CreateObject("roInput")
    input.SetMessagePort(port)
    input.EnableInput(true)
    scene = screen.CreateScene("MainScene")
    scene.launchArgs = SafeLaunchArgs(args)
    scene.launchSequence = 1
    screen.Show()

    while true
        msg = wait(0, port)
        if type(msg) = "roSGScreenEvent" and msg.isScreenClosed() then return
        if type(msg) = "roInputEvent" then
            inputArgs = msg.GetInfo()
            if type(inputArgs) = "roAssociativeArray" then
                DebugLaunchArgs(inputArgs)
                scene.launchArgs = inputArgs
                scene.launchSequence = scene.launchSequence + 1
            end if
        end if
    end while
end sub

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
