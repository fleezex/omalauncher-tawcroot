package dev.omalauncher.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ProcessTreeTest {
    private val tawcroot = "/data/app/~~x==/dev.omalauncher-y==/lib/arm64/libtawcroot.so"

    private fun proc(name: String) = File.createTempFile("proc", "").apply { delete(); mkdirs(); deleteOnExit() }.let {
        File(it, name).apply { writeText("1234 (bash) S 1 4242 4242 0 -1 4194560 1543 0 0 0 12 34 0 0 20 0 1 0 391 9338880 891 18446744073709551615\n") }
    }

    @Test
    fun tawcrootProcessesAreGuestProcesses() {
        assertTrue(guestProcess(tawcroot, tawcroot))
        assertTrue(guestProcess("/data/app/other/lib/arm64/libtawcroot.so", tawcroot))
        assertFalse(guestProcess("/data/app/~~x==/dev.omalauncher-y==/lib/arm64/libother.so", tawcroot))
        assertFalse(guestProcess("/system/bin/app_process64", tawcroot))
        assertFalse(guestProcess(null, tawcroot))
    }

    @Test
    fun statFieldsGiveSessionAndStart() {
        val fields = statFields(proc("stat").parentFile)!!
        assertEquals("4242", fields[3])
        assertEquals("12", fields[11])
        assertEquals("34", fields[12])
    }
}
