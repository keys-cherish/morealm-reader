package com.morealm.app.domain.db

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import com.morealm.app.domain.entity.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [28])
class ShelfFolderRoomTest {
    @Test fun `group folders stay independent and deleting a subtree retains books`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            db.bookDao().insert(Book("book", "测试书"))
            db.shelfGroupDao().insert(ShelfGroup("g1", "分组一"))
            db.shelfGroupDao().insert(ShelfGroup("g2", "分组二"))
            db.bookGroupDao().insert(BookGroup("root", "父目录", shelfGroupId = "g1"))
            db.bookGroupDao().insert(BookGroup("child", "子目录", parentId = "root", shelfGroupId = "g1"))
            db.bookGroupDao().insert(BookGroup("other", "另一目录", shelfGroupId = "g2"))
            db.shelfGroupDao().addBooks(listOf(ShelfGroupBook("g1", "book", folderId = "child"),
                ShelfGroupBook("g2", "book", folderId = "other")))
            assertNull(db.bookDao().getById("book")!!.folderId)
            db.bookGroupDao().deleteTree("root")
            assertNotNull(db.bookDao().getById("book"))
            assertNull(db.bookGroupDao().getById("child"))
            val relations = db.shelfGroupDao().getAllRelations().first().associateBy { it.groupId }
            assertNull(relations.getValue("g1").folderId)
            assertEquals("other", relations.getValue("g2").folderId)
            db.shelfGroupDao().deleteGroupWithMembers("g2")
            assertNull(db.bookGroupDao().getById("other"))
            assertNotNull(db.bookDao().getById("book"))
        } finally { db.close() }
    }

    @Test fun `schema 40 upgrades without losing existing folders or group members`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val file = context.getDatabasePath("shelf-migration-40")
        file.parentFile!!.mkdirs()
        val schema = Json.parseToJsonElement(File("schemas/com.morealm.app.domain.db.AppDatabase/40.json")
            .readText(Charsets.UTF_8)).jsonObject.getValue("database").jsonObject
        SQLiteDatabase.openOrCreateDatabase(file, null).use { old ->
            schema.getValue("entities").jsonArray.forEach { element ->
                val entity = element.jsonObject
                val table = entity.getValue("tableName").jsonPrimitive.content
                fun execute(sql: JsonElement) = old.execSQL(sql.jsonPrimitive.content.replace("${'$'}{TABLE_NAME}", table))
                execute(entity.getValue("createSql"))
                entity["indices"]?.jsonArray?.forEach { execute(it.jsonObject.getValue("createSql")) }
            }
            schema.getValue("setupQueries").jsonArray.forEach { old.execSQL(it.jsonPrimitive.content) }
            old.execSQL("INSERT INTO book_groups(id,name,sortOrder,pinned,autoKeywords,createdAt,auto) VALUES('old','旧目录',0,0,'',1,0)")
            old.execSQL("INSERT INTO shelf_groups(id,name,sortOrder,createdAt) VALUES('g','旧分组',0,1)")
            old.execSQL("INSERT INTO shelf_group_books(groupId,bookId,addedAt) VALUES('g','legacy-book',1)")
            old.version = 40
        }
        val db = Room.databaseBuilder(context, AppDatabase::class.java, file.name).allowMainThreadQueries().build()
        try {
            assertEquals("旧目录", db.bookGroupDao().getById("old")!!.name)
            assertNull(db.bookGroupDao().getById("old")!!.shelfGroupId)
            assertEquals("legacy-book", db.shelfGroupDao().getAllRelations().first().single().bookId)
            assertNull(db.shelfGroupDao().getAllRelations().first().single().folderId)
        } finally { db.close(); context.deleteDatabase(file.name) }
    }
}
