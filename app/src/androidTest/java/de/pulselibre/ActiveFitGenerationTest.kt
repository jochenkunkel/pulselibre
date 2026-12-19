package de.pulselibre

import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ActiveFitGenerationTest {
    @Test fun onlyMatchingActiveGenerationCounts() {
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE fit_decoder_generations(generation_id TEXT, source_sha256 TEXT, decoder_version TEXT, profile_version TEXT)")
            db.execSQL("CREATE TABLE fit_active_generations(source_sha256 TEXT, generation_id TEXT)")
            db.execSQL("""INSERT INTO fit_decoder_generations VALUES
                ('g1','active','2','p2'),('g2','inactive','2','p2'),
                ('g3','decoder','1','p2'),('g4','profile','2','p1'),
                ('g5','missing','2','p2'),('g6','inactive','1','p2')""")
            db.execSQL("INSERT INTO fit_active_generations VALUES ('active','g1'),('inactive','g6'),('decoder','g3'),('profile','g4')")
            val helper = CirqaDatabase(ApplicationProvider.getApplicationContext())
            try {
                assertEquals(setOf("active"), helper.activeFitSources(db, "2", "p2"))
            } finally { helper.close() }
        }
    }
}
