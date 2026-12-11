package com.example.android_voice_assistant;

// Talks to ShellService, which runs inside Shizuku with shell (adb) rights.
interface IShellService {

    // Reserved by Shizuku: it calls this when it stops the service.
    void destroy() = 16777114;

    // Runs ONE fixed command from DeviceControl and returns
    // "<exit code>\n<output>". Never pass user text to it.
    String run(String command) = 1;
}
