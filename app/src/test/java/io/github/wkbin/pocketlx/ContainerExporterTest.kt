package io.github.wkbin.pocketlx

import io.github.wkbin.pocketlx.container.ContainerExporter
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContainerExporterTest {

    @Test
    fun skipsTransientRuntimeAndPseudoMountPaths() {
        assertTrue(ContainerExporter.shouldSkip("proc/1/status"))
        assertTrue(ContainerExporter.shouldSkip("sys/kernel/mm"))
        assertTrue(ContainerExporter.shouldSkip("mnt/sdcard/DCIM/photo.jpg"))
        assertTrue(ContainerExporter.shouldSkip("tmp/wayland-0"))
        assertTrue(ContainerExporter.shouldSkip("tmp/.pocketlx_pulse"))
        assertTrue(ContainerExporter.shouldSkip("tmp/.pocketlx_gpu"))
        assertTrue(ContainerExporter.shouldSkip("tmp/.X11-unix/X0"))
        assertTrue(ContainerExporter.shouldSkip("dev/shm/.sysvshm_1"))

        assertFalse(ContainerExporter.shouldSkip("root/.bashrc"))
        assertFalse(ContainerExporter.shouldSkip("etc/os-release"))
        assertFalse(ContainerExporter.shouldSkip("usr/bin/python3"))
        assertFalse(ContainerExporter.shouldSkip("proc"))
    }
}
