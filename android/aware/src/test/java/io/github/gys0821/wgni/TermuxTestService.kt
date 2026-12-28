package io.github.gys0821.wgni

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import org.junit.Assert.*
import org.robolectric.Shadows.shadowOf

internal val termuxComponent = ComponentName("com.termux", "com.termux.app.RunCommandService")

internal fun installTermux(app: Application, grant: Boolean = true) {
    val pm = shadowOf(app.packageManager)
    val info = pm.addServiceIfNotPresent(termuxComponent)
    info.enabled = true
    info.exported = true
    info.permission = TermuxRelay.PERMISSION
    pm.addOrUpdateService(info)
    if (grant) shadowOf(app).grantPermissions(TermuxRelay.PERMISSION)
    else shadowOf(app).denyPermissions(TermuxRelay.PERMISSION)
}

internal fun assertRelayCommand(command: Intent) {
    val dir = "/data/data/com.termux/files/home/wgni-0.7.0"
    assertEquals(termuxComponent, command.component)
    assertEquals("com.termux.RUN_COMMAND", command.action)
    assertNull(command.data)
    assertNull(command.clipData)
    assertEquals(setOf("PATH", "ARGUMENTS", "WORKDIR", "BACKGROUND").map {
        "com.termux.RUN_COMMAND_$it"
    }.toSet(), command.extras?.keySet())
    assertEquals("/data/data/com.termux/files/usr/bin/bash", command.getStringExtra("com.termux.RUN_COMMAND_PATH"))
    assertEquals(listOf("$dir/relay.sh", "--auto"),
        command.getStringArrayExtra("com.termux.RUN_COMMAND_ARGUMENTS")?.toList())
    assertEquals(dir, command.getStringExtra("com.termux.RUN_COMMAND_WORKDIR"))
    assertTrue(command.getBooleanExtra("com.termux.RUN_COMMAND_BACKGROUND", false))
}
