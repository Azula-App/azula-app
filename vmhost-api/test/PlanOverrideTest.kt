import dev.azula.vmhost.HostPlan
import dev.azula.vmhost.MIN_PLAN_MEMORY_MB
import dev.azula.vmhost.PlanOverride
import kotlin.test.Test
import kotlin.test.assertEquals

class PlanOverrideTest {
    // The Pixel 10a's plan: 2560 MB by default, 3072 MB at most.
    private val plan = HostPlan(cpus = 4, memoryMb = 2560, diskGb = 16, downloadMb = 300, maxMemoryMb = 3072)

    @Test fun nullFieldsKeepThePlan() {
        assertEquals(plan, PlanOverride().applyTo(plan))
    }

    @Test fun anOverrideWithinTheCeilingApplies() {
        assertEquals(3072, PlanOverride(memoryMb = 3072).applyTo(plan).memoryMb)
        assertEquals(1024, PlanOverride(memoryMb = 1024).applyTo(plan).memoryMb)
        assertEquals(20, PlanOverride(diskGb = 20).applyTo(plan).diskGb)
    }

    @Test fun theCeilingHoldsForAStoredOverride() {
        assertEquals(3072, PlanOverride(memoryMb = 3073).applyTo(plan).memoryMb)
        assertEquals(3072, PlanOverride(memoryMb = 1 shl 20).applyTo(plan).memoryMb)
    }

    @Test fun anOverrideFromTheOldCeilingIsBroughtDown() {
        // 0.0.10 allowed 1.5x half of RAM: 5376 MB on the 10a, where 3584 already starved the phone.
        assertEquals(3072, PlanOverride(memoryMb = 5376).applyTo(plan).memoryMb)
    }

    @Test fun nonsenseDoesNotStarveTheGuest() {
        assertEquals(MIN_PLAN_MEMORY_MB, PlanOverride(memoryMb = 0).applyTo(plan).memoryMb)
        assertEquals(MIN_PLAN_MEMORY_MB, PlanOverride(memoryMb = -5).applyTo(plan).memoryMb)
        assertEquals(MIN_PLAN_MEMORY_MB, PlanOverride(memoryMb = 10).applyTo(plan.copy(memoryMb = 512, maxMemoryMb = 512)).memoryMb)
    }

    @Test fun storedTextRoundTripsAndOldOnesStillApply() {
        val o = PlanOverride.decode("""{"memoryMb":9999,"unknown":1}""")!!
        assertEquals(3072, o.applyTo(plan).memoryMb)
    }
}
