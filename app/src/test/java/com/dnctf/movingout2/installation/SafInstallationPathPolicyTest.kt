package com.dnctf.movingout2.installation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SafInstallationPathPolicyTest {
    @Test
    fun acceptsNestedUnityMetadataPath() {
        assertEquals(
            listOf("mo2_Data", "il2cpp_data", "Metadata", "global-metadata.dat"),
            SafInstallationPathPolicy.segments("mo2_Data/il2cpp_data/Metadata/global-metadata.dat")
        )
    }

    @Test
    fun rejectsTraversalAndAbsolutePaths() {
        assertNull(SafInstallationPathPolicy.segments("../mo2.exe"))
        assertNull(SafInstallationPathPolicy.segments("mo2_Data/../../outside"))
        assertNull(SafInstallationPathPolicy.segments("/mo2_Data/globalgamemanagers"))
        assertNull(SafInstallationPathPolicy.segments("\\mo2_Data\\globalgamemanagers"))
    }

    @Test
    fun rejectsEmptyDotAndDotDotSegments() {
        assertNull(SafInstallationPathPolicy.segments(""))
        assertNull(SafInstallationPathPolicy.segments("mo2_Data//Metadata"))
        assertNull(SafInstallationPathPolicy.segments("mo2_Data/./Metadata"))
        assertNull(SafInstallationPathPolicy.segments("mo2_Data/../Metadata"))
    }

    @Test
    fun rejectsBackslashAndNulInsideSegments() {
        assertFalse(SafInstallationPathPolicy.isSafeSegment("mo2_Data\\Metadata"))
        assertFalse(SafInstallationPathPolicy.isSafeSegment("mo2_Data\u0000"))
    }

    @Test
    fun acceptsCasePreservingSingleSegments() {
        assertTrue(SafInstallationPathPolicy.isSafeSegment("MO2_Data"))
        assertTrue(SafInstallationPathPolicy.isSafeSegment("global-metadata.dat"))
    }
}
