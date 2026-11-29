package dev.azula.vmhost

/** What hosting would use. Defaults chosen by [evaluateCapability]; S1's "advanced" panel changes them. */
data class HostPlan(
    /** vCPUs the guest keeps online: AVF gives it one per core, and its seed takes half offline. */
    val cpus: Int,
    val memoryMb: Int,
    val diskGb: Int,
    val downloadMb: Int,
    /** The most memory an override may give the guest: the "advanced" stepper's ceiling. */
    val maxMemoryMb: Int = memoryMb,
)

/** Why a phone can't host. One plain sentence per reason lives in [CannotHost.message]. */
enum class CannotHostReason {
    ANDROID_TOO_OLD,
    /** The broker library isn't in this install (an ABI other than arm64-v8a). */
    UNSUPPORTED_ABI,
    AVF_UNAVAILABLE,
    PROTECTED_VMS_ONLY,
    LOW_RAM,
    LOW_STORAGE,
    HIDDEN_API_BLOCKED,
}

/** The S1 outcome. Typed so screens render the pass card or the single fail sentence. */
sealed interface CapabilityResult {
    data class CanHost(val plan: HostPlan) : CapabilityResult
    data class CannotHost(val reason: CannotHostReason, val message: String) : CapabilityResult
}

/** Everything the check reads, gathered by the platform (vmhost-real) so [evaluateCapability] stays pure. */
data class CapabilityInputs(
    val sdkInt: Int,
    /** The VirtualMachineManager system service exists. */
    val avfServicePresent: Boolean,
    /** getCapabilities() has CAPABILITY_NON_PROTECTED_VM. */
    val nonProtectedVmSupported: Boolean,
    /** getCapabilities() has CAPABILITY_PROTECTED_VM. */
    val protectedVmSupported: Boolean,
    val totalRamBytes: Long,
    val freeStorageBytes: Long,
    val cpuCount: Int,
    /** The hidden-API exemption took effect (the @hide AVF custom-image API is reachable). */
    val hiddenApiWorks: Boolean,
    /** the device installs the arm64-v8a native libs (libazula_host.so ships for that ABI only) (the app ships it for arm64-v8a only). */
    val hostLibraryPresent: Boolean = true,
)

const val MIN_SDK_INT = 34
const val MIN_RAM_BYTES = 6L shl 30
const val MIN_FREE_BYTES = 20L shl 30
const val DEFAULT_DISK_GB = 16
const val DOWNLOAD_MB = 400
private const val MEMORY_STEP_MB = 512

/**
 * RAM the default leaves the phone. Guest memory stays resident on the phone (shared memory,
 * with no balloon), and on the Pixel 10a (7.4 GiB) a guest of 3584 MB starved Android: lmkd
 * kills, and the host app too slow to answer or to stop. 3072 MB was fine (azula-docs
 * compute-host-performance 3.7).
 */
private const val DEFAULT_PHONE_RESERVE_MB = 4608L
/** RAM the "advanced" ceiling leaves the phone: 3072 MB of guest on the 10a, the most measured fine. */
private const val CEILING_PHONE_RESERVE_MB = 4096L

/** Default guest memory: `min(RAM / 2, RAM - 4.5 GiB)`, floored to 512 MB, at least [MIN_PLAN_MEMORY_MB]. */
fun defaultMemoryMb(totalRamBytes: Long): Int {
    val ram = totalRamBytes shr 20
    return floorToStep(minOf(ram / 2, ram - DEFAULT_PHONE_RESERVE_MB)).coerceAtLeast(MIN_PLAN_MEMORY_MB)
}

/** The memory ceiling: `RAM - 4 GiB`, floored to 512 MB, and never below the default. */
fun maxMemoryMb(totalRamBytes: Long): Int =
    maxOf(defaultMemoryMb(totalRamBytes), floorToStep((totalRamBytes shr 20) - CEILING_PHONE_RESERVE_MB))

/** vCPUs the guest keeps online for [cores] phone cores: half, rounded up (the seed's azula-cpus). */
fun guestCpus(cores: Int): Int = (cores.coerceAtLeast(1) + 1) / 2

private fun floorToStep(mb: Long): Int = (mb.coerceAtLeast(0) / MEMORY_STEP_MB * MEMORY_STEP_MB).toInt()

/**
 * The capability check (design D9 S1). Pure: checks run in the order the user
 * could fix them (OS, hypervisor, RAM, storage), the hidden-API probe last because
 * it is the only one that needs the exemption to have been attempted.
 *
 * The plan defaults: [defaultMemoryMb] (ceiling [maxMemoryMb]), half the cores
 * ([guestCpus]), and a disk of `min(16 GiB, 25% of free space)`.
 */
fun evaluateCapability(i: CapabilityInputs): CapabilityResult {
    fun no(reason: CannotHostReason, message: String) = CapabilityResult.CannotHost(reason, message)
    if (i.sdkInt < MIN_SDK_INT) {
        return no(CannotHostReason.ANDROID_TOO_OLD, "needs android 14 or newer · this phone runs android ${androidRelease(i.sdkInt)}")
    }
    if (!i.hostLibraryPresent) {
        return no(CannotHostReason.UNSUPPORTED_ABI, "this phone can't run azula vms — they need a 64-bit arm cpu")
    }
    if (!i.avfServicePresent) {
        return no(CannotHostReason.AVF_UNAVAILABLE, "this phone can't run azula vms — it has no virtualization service")
    }
    if (!i.nonProtectedVmSupported) {
        return if (i.protectedVmSupported) {
            no(CannotHostReason.PROTECTED_VMS_ONLY, "this phone can't run azula vms — its hypervisor only allows protected vms")
        } else {
            no(CannotHostReason.AVF_UNAVAILABLE, "this phone can't run azula vms — its hypervisor doesn't support them")
        }
    }
    if (i.totalRamBytes < MIN_RAM_BYTES) {
        return no(CannotHostReason.LOW_RAM, "needs 6 GB of ram · this phone has ${gb(i.totalRamBytes)}")
    }
    if (i.freeStorageBytes < MIN_FREE_BYTES) {
        return no(CannotHostReason.LOW_STORAGE, "needs 20 GB free · ${gb(i.freeStorageBytes)} free now")
    }
    if (!i.hiddenApiWorks) {
        return no(CannotHostReason.HIDDEN_API_BLOCKED, "this android version blocks the vm api azula needs")
    }
    val diskGb = diskSizeGb(i.freeStorageBytes)
    return CapabilityResult.CanHost(
        HostPlan(
            cpus = guestCpus(i.cpuCount),
            memoryMb = defaultMemoryMb(i.totalRamBytes),
            diskGb = diskGb,
            downloadMb = DOWNLOAD_MB,
            maxMemoryMb = maxMemoryMb(i.totalRamBytes),
        ),
    )
}

/** The guest disk's default size (design D9): `min(16 GiB, 25% of free space)`, in whole GiB. */
fun diskSizeGb(freeBytes: Long): Int =
    minOf(DEFAULT_DISK_GB.toLong(), (freeBytes shr 30) / 4).toInt().coerceAtLeast(0)

/** The unpacked image (`disk.raw`) is 3 GiB. */
const val RAW_IMAGE_BYTES = 3L shl 30

/** Spare room beyond the image while it is unpacked (the guest's first boot writes too). */
const val PROVISION_HEADROOM_BYTES = 1L shl 30

/**
 * Bytes setup still needs to write: what's left of the archive, the unpacked disk, and
 * headroom. The archive and the disk coexist while unpacking.
 */
fun provisionNeededBytes(remainingDownloadBytes: Long): Long =
    remainingDownloadBytes.coerceAtLeast(0) + RAW_IMAGE_BYTES + PROVISION_HEADROOM_BYTES

/**
 * Setup's own free-space check, before anything is downloaded (design D9 S3's "low storage"):
 * null when there is room, else the one-line [CapabilityResult.CannotHost] ("needs X GB
 * free · Y GB free now"). [remainingDownloadBytes] is the archive's real size less any
 * bytes already on disk.
 */
fun evaluateProvisionSpace(freeBytes: Long, remainingDownloadBytes: Long): CapabilityResult.CannotHost? {
    val need = provisionNeededBytes(remainingDownloadBytes)
    if (freeBytes >= need) return null
    return CapabilityResult.CannotHost(
        CannotHostReason.LOW_STORAGE,
        "needs ${gbUp(need)} free · ${gb(freeBytes)} free now",
    )
}

private fun gbUp(bytes: Long): String {
    val tenths = (bytes * 10 + (1L shl 30) - 1) shr 30
    return "${tenths / 10}.${tenths % 10} GB".replace(".0 GB", " GB")
}

private fun gb(bytes: Long): String {
    val tenths = (bytes * 10 + (1L shl 29)) shr 30
    return "${tenths / 10}.${tenths % 10} GB".replace(".0 GB", " GB")
}

private fun androidRelease(sdk: Int): String = when {
    sdk >= 33 -> "13"
    sdk == 32 -> "12L"
    sdk == 31 -> "12"
    sdk == 30 -> "11"
    sdk == 29 -> "10"
    else -> "9 or older"
}
