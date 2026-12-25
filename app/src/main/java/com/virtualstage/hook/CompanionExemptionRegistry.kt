package com.virtualstage.hook

import android.content.pm.PackageManager

/**
 * Tracks companion automation packages (e.g. FGA) that should inherit Doze, freezer, and
 * background-network exemptions while any app is actively staged on a VirtualDisplay.
 * Kept separate from VirtualStageModule to minimize upstream merge conflicts.
 */
internal class CompanionExemptionRegistry {
    @Volatile private var activeUids: Set<Int> = emptySet()
    @Volatile private var activeAppIds: Set<Int> = emptySet()
    @Volatile private var activePackages: Set<String> = emptySet()

    @Volatile private var cachedUids: Set<Int> = emptySet()
    @Volatile private var cachedAppIds: Set<Int> = emptySet()
    @Volatile private var cachedPackages: Set<String> = emptySet()
    @Volatile private var lastResolveMs: Long = 0L

    fun sync(hasStagedTasks: Boolean, pm: PackageManager?) {
        if (!hasStagedTasks) {
            activeUids = emptySet()
            activeAppIds = emptySet()
            activePackages = emptySet()
            return
        }
        val now = System.currentTimeMillis()
        if (cachedPackages.isEmpty() || now - lastResolveMs >= 60_000L) {
            if (pm != null) {
                val newUids = HashSet<Int>(COMPANION_PACKAGES.size)
                val newAppIds = HashSet<Int>(COMPANION_PACKAGES.size)
                val newPkgs = HashSet<String>(COMPANION_PACKAGES.size)
                for (pkg in COMPANION_PACKAGES) {
                    val uid = runCatching { pm.getPackageUid(pkg, 0) }.getOrNull()
                        ?: runCatching { pm.getPackageUid(pkg, 0x00400000 /* MATCH_ANY_USER */) }.getOrNull()
                    if (uid != null && uid > 0) {
                        newUids.add(uid)
                        newPkgs.add(pkg)
                        if (uid >= HookExemptionPolicy.FIRST_APPLICATION_UID) {
                            newAppIds.add(uid % HookExemptionPolicy.PER_USER_RANGE)
                        }
                    }
                }
                cachedUids = newUids
                cachedAppIds = newAppIds
                cachedPackages = newPkgs
                lastResolveMs = now
            }
        }
        activeUids = cachedUids
        activeAppIds = cachedAppIds
        activePackages = cachedPackages
    }

    fun isUidExempt(uid: Int): Boolean {
        if (uid <= 0) return false
        if (uid in activeUids) return true
        return uid >= HookExemptionPolicy.FIRST_APPLICATION_UID &&
            (uid % HookExemptionPolicy.PER_USER_RANGE) in activeAppIds
    }

    fun isPackageExempt(pkg: String): Boolean = pkg in activePackages

    companion object {
        private val COMPANION_PACKAGES = setOf(
            "io.github.fate_grand_automata",
            "io.github.fate_grand_automata.debug",
            "io.github.fate_grand_automata.test"
        )
    }
}
