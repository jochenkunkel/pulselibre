package de.pulselibre

import de.pulselibre.fit.FitDataMessageReader
import de.pulselibre.fit.FitDefinitionMessageReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class FitDataMessageReaderTest {
    @Test fun resolvesStandardAndDeveloperFieldOffsetsForNormalRecord() {
        val standardField = FitDefinitionMessageReader.FieldDefinition(3, 2, 0x84)
        val secondField = FitDefinitionMessageReader.FieldDefinition(4, 1, 2)
        val developerField = FitDefinitionMessageReader.DeveloperFieldDefinition(7, 2, 5)
        val definition = definition(listOf(standardField, secondField), listOf(developerField))

        val parsed = FitDataMessageReader.read(
            byteArrayOf(3, 0x34, 0x12, 0x07, 0x55, 0x66), 0, 6, definitions(definition)
        )

        assertEquals(3, parsed?.localType)
        assertFalse(parsed?.definition?.bigEndian ?: true)
        assertEquals(mapOf(standardField to 1, secondField to 3), parsed?.fieldOffsets)
        assertEquals(mapOf(developerField to 4), parsed?.developerFieldOffsets)
        assertEquals(6, parsed?.nextCursor)
    }

    @Test fun resolvesCompressedRecordLocalTypeFromItsHeader() {
        val field = FitDefinitionMessageReader.FieldDefinition(1, 1, 2)
        val definition = definition(listOf(field))
        val definitions = arrayOfNulls<FitDefinitionMessageReader.Definition>(16).apply {
            this[2] = definition
        }

        val parsed = FitDataMessageReader.read(byteArrayOf(0xc1.toByte(), 0x7f), 0, 2, definitions)

        assertEquals(2, parsed?.localType)
        assertEquals(1, parsed?.fieldOffsets?.get(field))
        assertEquals(2, parsed?.nextCursor)
    }

    @Test fun rejectsMissingDefinitionsReservedBitsAndTruncatedFields() {
        val validDefinition = definition(listOf(FitDefinitionMessageReader.FieldDefinition(1, 2, 0x84)))
        assertNull(FitDataMessageReader.read(byteArrayOf(3), 0, 1, emptyDefinitions()))
        assertNull(FitDataMessageReader.read(byteArrayOf(0x23), 0, 1, definitions(validDefinition)))
        assertNull(FitDataMessageReader.read(byteArrayOf(3, 0), 0, 2, definitions(validDefinition)))
        assertNull(FitDataMessageReader.read(byteArrayOf(3), 0, 2, definitions(validDefinition)))
    }

    @Test fun rejectsTruncatedDeveloperPayloadAndInvalidBounds() {
        val developerField = FitDefinitionMessageReader.DeveloperFieldDefinition(7, 2, 5)
        val definition = definition(emptyList(), listOf(developerField))

        assertNull(FitDataMessageReader.read(byteArrayOf(3, 1), 0, 2, definitions(definition)))
        assertNull(FitDataMessageReader.read(byteArrayOf(3, 1), 0, 3, definitions(definition)))
        assertNull(FitDataMessageReader.read(byteArrayOf(3), -1, 1, definitions(definition)))
    }

    private fun definition(
        fields: List<FitDefinitionMessageReader.FieldDefinition>,
        developerFields: List<FitDefinitionMessageReader.DeveloperFieldDefinition> = emptyList()
    ) = FitDefinitionMessageReader.Definition(20, false, fields, developerFields)

    private fun definitions(definition: FitDefinitionMessageReader.Definition) =
        arrayOfNulls<FitDefinitionMessageReader.Definition>(16).apply { this[3] = definition }

    private fun emptyDefinitions() = arrayOfNulls<FitDefinitionMessageReader.Definition>(16)
}
