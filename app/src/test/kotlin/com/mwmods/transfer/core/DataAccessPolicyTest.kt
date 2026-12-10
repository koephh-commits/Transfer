// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DataAccessPolicyTest {

    @Test
    fun android10AndBelow_reachesBothAreasDirectly() {
        for (sdk in intArrayOf(21, 26, 28, 29)) {
            assertEquals(DataAccess.DIRECT, DataAccessPolicy.accessFor(sdk, GroupKind.OBB))
            assertEquals(DataAccess.DIRECT, DataAccessPolicy.accessFor(sdk, GroupKind.APP_DATA))
        }
    }

    @Test
    fun android11And12_useAFolderGrantForBoth() {
        for (sdk in intArrayOf(30, 31, 32)) {
            assertEquals(DataAccess.FOLDER_GRANT, DataAccessPolicy.accessFor(sdk, GroupKind.OBB))
            assertEquals(DataAccess.FOLDER_GRANT, DataAccessPolicy.accessFor(sdk, GroupKind.APP_DATA))
        }
    }

    @Test
    fun android13Plus_obbGoesThroughTheInstallerPermission() {
        for (sdk in intArrayOf(33, 34, 35, 36)) {
            assertEquals(DataAccess.INSTALLER, DataAccessPolicy.accessFor(sdk, GroupKind.OBB))
            assertTrue(DataAccessPolicy.isSupported(sdk, GroupKind.OBB))
        }
    }

    @Test
    fun android13Plus_gameDataStaysUnsupported() {
        for (sdk in intArrayOf(33, 34, 35, 36)) {
            assertEquals(DataAccess.NONE, DataAccessPolicy.accessFor(sdk, GroupKind.APP_DATA))
            assertFalse(DataAccessPolicy.isSupported(sdk, GroupKind.APP_DATA))
        }
    }

    @Test
    fun otherKinds_neverGetSpecialAccess() {
        for (sdk in intArrayOf(21, 29, 30, 32, 33, 35)) {
            assertEquals(DataAccess.NONE, DataAccessPolicy.accessFor(sdk, GroupKind.FILE))
            assertEquals(DataAccess.NONE, DataAccessPolicy.accessFor(sdk, GroupKind.APP))
        }
    }

    @Test
    fun theBoundariesAreExact() {
        assertEquals(DataAccess.DIRECT, DataAccessPolicy.accessFor(29, GroupKind.OBB))
        assertEquals(DataAccess.FOLDER_GRANT, DataAccessPolicy.accessFor(30, GroupKind.OBB))
        assertEquals(DataAccess.FOLDER_GRANT, DataAccessPolicy.accessFor(32, GroupKind.OBB))
        assertEquals(DataAccess.INSTALLER, DataAccessPolicy.accessFor(33, GroupKind.OBB))
    }

    @Test
    fun onlyFolderGrantAndInstallerCanWait() {
        assertTrue(DataAccess.FOLDER_GRANT.canWait)
        assertTrue(DataAccess.INSTALLER.canWait)
        assertFalse(DataAccess.DIRECT.canWait)
        assertFalse(DataAccess.NONE.canWait)
    }
}
