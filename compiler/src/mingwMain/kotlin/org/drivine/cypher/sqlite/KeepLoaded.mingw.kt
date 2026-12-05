@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.drivine.cypher.sqlite

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import platform.windows.GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS
import platform.windows.GET_MODULE_HANDLE_EX_FLAG_PIN
import platform.windows.GetModuleHandleExW
import platform.windows.HMODULEVar

/**
 * The DLL holding [entry], pinned: GET_MODULE_HANDLE_EX_FLAG_PIN keeps it loaded until the process ends, whatever
 * FreeLibrary is called after.
 */
internal actual fun pin(entry: COpaquePointer): Boolean = memScoped {
    val module = alloc<HMODULEVar>()
    GetModuleHandleExW(
        (GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS or GET_MODULE_HANDLE_EX_FLAG_PIN).toUInt(),
        entry.reinterpret(),
        module.ptr,
    ) != 0
}
