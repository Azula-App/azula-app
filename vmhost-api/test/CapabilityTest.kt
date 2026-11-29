import dev.azula.vmhost.CannotHostReason
import dev.azula.vmhost.CapabilityInputs
import dev.azula.vmhost.CapabilityResult
import dev.azula.vmhost.evaluateCapability
import dev.azula.vmhost.guestCpus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CapabilityTest {
    private val gib = 1L shl 30

    private fun ok() = CapabilityInputs(
        sdkInt = 36, avfServicePresent = true, nonProtectedVmSupported = true, protectedVmSupported = true,
        totalRamBytes = 8 * gib, freeStorageBytes = 64 * gib, cpuCount = 8, hiddenApiWorks = true,
    )

    private fun reason(i: CapabilityInputs) = assertIs<CapabilityResult.CannotHost>(evaluateCapability(i)).reason

    @Test fun passesWithDefaults() {
        val plan = assertIs<CapabilityResult.CanHost>(evaluateCapability(ok())).plan
        assertEquals(4, plan.cpus) // half of 8 cores
        assertEquals(3584, plan.memoryMb) // 8 GiB - 4.5 GiB, under half
        assertEquals(4096, plan.maxMemoryMb) // 8 GiB - 4 GiB
        assertEquals(16, plan.diskGb)
        assertEquals(400, plan.downloadMb)
    }

    @Test fun pixel10aGets2560WithA3072Ceiling() {
        // MemTotal 7752908 kB. 3584 MB starved it; 2560 and 3072 kept it responsive (compute-host-performance 3.7).
        val plan = assertIs<CapabilityResult.CanHost>(evaluateCapability(ok().copy(totalRamBytes = 7752908L * 1024))).plan
        assertEquals(2560, plan.memoryMb)
        assertEquals(3072, plan.maxMemoryMb)
    }

    @Test fun bigPhonesKeepHalf() {
        val plan = assertIs<CapabilityResult.CanHost>(evaluateCapability(ok().copy(totalRamBytes = 12 * gib))).plan
        assertEquals(6144, plan.memoryMb)
        assertEquals(8192, plan.maxMemoryMb)
    }

    @Test fun cpusAreHalfRoundedUp() {
        assertEquals(1, guestCpus(1))
        assertEquals(1, guestCpus(0))
        assertEquals(4, guestCpus(7))
        assertEquals(4, guestCpus(8))
        assertEquals(5, guestCpus(9))
    }

    @Test fun diskIsQuarterOfFreeSpaceWhenSmallerThan16() {
        val plan = assertIs<CapabilityResult.CanHost>(evaluateCapability(ok().copy(freeStorageBytes = 24 * gib))).plan
        assertEquals(6, plan.diskGb)
    }

    @Test fun memoryFloorsToStep() {
        // 6 GiB phone: 6144 - 4608 = 1536 MB, already a multiple of 512.
        assertEquals(1536, assertIs<CapabilityResult.CanHost>(evaluateCapability(ok().copy(totalRamBytes = 6 * gib))).plan.memoryMb)
        // 7.5 GiB reported: 7680 - 4608 = 3072 MB.
        assertEquals(3072, assertIs<CapabilityResult.CanHost>(evaluateCapability(ok().copy(totalRamBytes = 7680L shl 20))).plan.memoryMb)
        // 7000 MB: 2392, floored to 2048.
        assertEquals(2048, assertIs<CapabilityResult.CanHost>(evaluateCapability(ok().copy(totalRamBytes = 7000L shl 20))).plan.memoryMb)
    }

    @Test fun oldAndroid() = assertEquals(CannotHostReason.ANDROID_TOO_OLD, reason(ok().copy(sdkInt = 33)))

    @Test fun missingHostLibrary() = assertEquals(CannotHostReason.UNSUPPORTED_ABI, reason(ok().copy(hostLibraryPresent = false)))

    @Test fun noAvfService() = assertEquals(CannotHostReason.AVF_UNAVAILABLE, reason(ok().copy(avfServicePresent = false)))

    @Test fun protectedOnly() {
        val r = evaluateCapability(ok().copy(nonProtectedVmSupported = false))
        val c = assertIs<CapabilityResult.CannotHost>(r)
        assertEquals(CannotHostReason.PROTECTED_VMS_ONLY, c.reason)
        assertTrue("only allows protected vms" in c.message)
    }

    @Test fun noVmsAtAll() =
        assertEquals(CannotHostReason.AVF_UNAVAILABLE, reason(ok().copy(nonProtectedVmSupported = false, protectedVmSupported = false)))

    @Test fun lowRam() = assertEquals(CannotHostReason.LOW_RAM, reason(ok().copy(totalRamBytes = 4 * gib)))

    @Test fun lowStorageMessageSaysWhatIsFree() {
        val c = assertIs<CapabilityResult.CannotHost>(evaluateCapability(ok().copy(freeStorageBytes = 9 * gib)))
        assertEquals(CannotHostReason.LOW_STORAGE, c.reason)
        assertEquals("needs 20 GB free · 9 GB free now", c.message)
    }

    @Test fun hiddenApiBlockedChecksLast() {
        assertEquals(CannotHostReason.HIDDEN_API_BLOCKED, reason(ok().copy(hiddenApiWorks = false)))
        // A phone that fails an earlier, user-fixable check reports that one first.
        assertEquals(CannotHostReason.LOW_STORAGE, reason(ok().copy(hiddenApiWorks = false, freeStorageBytes = gib)))
    }
}
