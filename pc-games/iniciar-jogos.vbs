' Starts the PC games agent with no window (put a shortcut to this file in shell:startup).
' Also its safety net: if the agent stops (a crash, a Python error), it starts again within seconds,
' so the TV never finds the PC without it. Only one copy runs, even when this file is opened twice.
Set sh = CreateObject("WScript.Shell")
dir = CreateObject("Scripting.FileSystemObject").GetParentFolderName(WScript.ScriptFullName)
Set wmi = GetObject("winmgmts:\\.\root\cimv2")

' A busy WMI service can answer "quota violation" (8004106C). Then: no error box,
' reconnect, and assume the agent is running so no duplicate copy starts.
Function Running(pattern)
    On Error Resume Next
    Dim res
    Set res = wmi.ExecQuery("SELECT ProcessId FROM Win32_Process WHERE CommandLine LIKE '%" & pattern & "%' AND Name LIKE 'python%'")
    Running = (res.Count > 0)
    If Err.Number <> 0 Then
        Err.Clear
        Running = True
        Set wmi = GetObject("winmgmts:\\.\root\cimv2")
    End If
    Set res = Nothing
End Function

Function OtherKeeper()
    On Error Resume Next
    OtherKeeper = False
    Set me_ = wmi.ExecQuery("SELECT ProcessId FROM Win32_Process WHERE Name = 'wscript.exe' AND CommandLine LIKE '%iniciar-jogos.vbs%'")
    OtherKeeper = me_.Count > 1
End Function

If OtherKeeper() Then WScript.Quit

Do
    If Not Running("games_agent.py") Then
        sh.Run "python """ & dir & "\games_agent.py""", 0, False
    End If
    WScript.Sleep 15000
Loop
