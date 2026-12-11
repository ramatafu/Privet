package com.ramka.storage.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.room.migration.Migration
import net.sqlcipher.database.SupportFactory

@Database(
    entities = [
        ContactEntity::class, MessageEntity::class, OutboxEntity::class, GroupEntity::class, GroupMemberEntity::class,
        GroupRosterEntity::class, GroupMessageEntity::class, GroupDeliveryEntity::class, GroupInviteEntity::class
    ],
    version = 12,
    exportSchema = true
)
abstract class RamkaDatabase : RoomDatabase() {
    abstract fun contactDao(): ContactDao
    abstract fun messageDao(): MessageDao
    abstract fun outboxDao(): OutboxDao
    abstract fun groupDao(): GroupDao

    companion object {

        /**
         * v1 -> v2: добавлена таблица `outbox` (§4.5, ЭТАП B.1) и две новые колонки
         * в `messages` — `remoteMessageId`/`readAckSent` (ЭТАП B.5, DELIVERED/READ-ACK).
         * Таблица contacts и существующие колонки messages не меняются — переписка
         * и контакты НЕ теряются.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `outbox` (
                        `messageLocalId` TEXT NOT NULL PRIMARY KEY,
                        `contactId` TEXT NOT NULL,
                        `attemptCount` INTEGER NOT NULL,
                        `nextAttemptAtEpochMillis` INTEGER NOT NULL,
                        `createdAtEpochMillis` INTEGER NOT NULL,
                        FOREIGN KEY(`messageLocalId`) REFERENCES `messages`(`localId`) ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_outbox_messageLocalId` ON `outbox` (`messageLocalId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_outbox_contactId` ON `outbox` (`contactId`)")

                db.execSQL("ALTER TABLE `messages` ADD COLUMN `remoteMessageId` TEXT")
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `readAckSent` INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * v2 -> v3: добавлена колонка `contacts.unreadCount` (UX-правка — счётчик
         * непрочитанных в списке контактов). DEFAULT 0 — у существующих строк
         * счётчик просто обнуляется, ничего не теряется.
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `contacts` ADD COLUMN `unreadCount` INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * v3 -> v4: файловые сообщения (этап 6.4) — пять колонок в `messages`. У существующих
         * (текстовых) строк file* = NULL, fileProgress = 0: переписка не теряется.
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `fileName` TEXT")
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `fileSize` INTEGER")
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `fileMimeType` TEXT")
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `fileUri` TEXT")
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `fileProgress` INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * v4 -> v5: колонка `contacts.photoUri` (локальное фото контакта, управление контактами).
         * Nullable без DEFAULT — у существующих строк NULL (заглушка с первой буквой), ничего не теряется.
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `contacts` ADD COLUMN `photoUri` TEXT")
            }
        }

        /**
         * v5 -> v6: колонка `contacts.isSelf` («Избранное»). NOT NULL DEFAULT 0 — все существующие
         * контакты остаются обычными, ничего не теряется. Саму запись «Избранного» создаёт
         * ContactRepository.getOrCreateSelfContact() при старте приложения.
         */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `contacts` ADD COLUMN `isSelf` INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * v6 -> v7: колонка `contacts.yggmailAddress` (необязательный адрес в сети Yggdrasil). Nullable без
         * DEFAULT: у существующих контактов NULL, ничего не теряется, они работают как раньше.
         */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `contacts` ADD COLUMN `yggmailAddress` TEXT")
            }
        }

        /**
         * v7 -> v8 (Privet): колонка `contacts.nodeId` — ID Meshtastic-ноды контакта (основной идентификатор в LoRa).
         * Nullable без DEFAULT: у существующих контактов NULL, ничего не теряется. Индекс пока не нужен
         * (поиск по nodeId появится вместе с LoRa-транспортом; тогда это будет MIGRATION 8 -> 9 или правка здесь до релиза).
         */
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `contacts` ADD COLUMN `nodeId` TEXT")
            }
        }

        /**
         * v8 -> v9 (Privet, каркас групп): таблицы `groups` и `group_members`. Существующие таблицы не меняются — контакты и
         * переписка не теряются. Ключ группы до этапа L8 — пустой BLOB (заглушка).
         */
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `groups` (`groupId` TEXT NOT NULL, `name` TEXT NOT NULL, `groupKey` BLOB NOT NULL, " +
                        "`keyEpoch` INTEGER NOT NULL, `createdAtEpochMillis` INTEGER NOT NULL, PRIMARY KEY(`groupId`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `group_members` (`groupId` TEXT NOT NULL, `contactId` TEXT NOT NULL, " +
                        "PRIMARY KEY(`groupId`, `contactId`), " +
                        "FOREIGN KEY(`groupId`) REFERENCES `groups`(`groupId`) ON UPDATE NO ACTION ON DELETE CASCADE, " +
                        "FOREIGN KEY(`contactId`) REFERENCES `contacts`(`localId`) ON UPDATE NO ACTION ON DELETE CASCADE)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_group_members_contactId` ON `group_members` (`contactId`)")
            }
        }

        /** v9 -> v10 (L6): причина последней неудачи доставки в Outbox. Колонка допускает NULL; существующие записи не меняются. */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `outbox` ADD COLUMN `lastError` TEXT")
            }
        }

        /**
         * v10 -> v11 (L8, групповая криптография): у `groups` — роль и идентификаторы внутри группы, у `group_members` — `memberId`;
         * новые таблицы `group_roster`, `group_messages`, `group_deliveries`, `group_invites`. Существующие группы-заглушки L4.5 остаются
         * (isCreator = 1, ключа у них нет — писать в них нельзя до пересоздания). Личные сообщения, контакты и Outbox не меняются.
         */
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `groups` ADD COLUMN `isCreator` INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE `groups` ADD COLUMN `creatorContactId` TEXT")
                db.execSQL("ALTER TABLE `groups` ADD COLUMN `selfMemberId` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `groups` ADD COLUMN `creatorMemberId` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `group_members` ADD COLUMN `memberId` TEXT NOT NULL DEFAULT ''")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `group_roster` (`groupId` TEXT NOT NULL, `memberId` TEXT NOT NULL, `name` TEXT NOT NULL, `joined` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`groupId`, `memberId`), " +
                        "FOREIGN KEY(`groupId`) REFERENCES `groups`(`groupId`) ON UPDATE NO ACTION ON DELETE CASCADE)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `group_messages` (`id` TEXT NOT NULL, `groupId` TEXT NOT NULL, `senderMemberId` TEXT NOT NULL, `text` TEXT NOT NULL, " +
                        "`encryptedPayload` BLOB NOT NULL, `outgoing` INTEGER NOT NULL, `status` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`), " +
                        "FOREIGN KEY(`groupId`) REFERENCES `groups`(`groupId`) ON UPDATE NO ACTION ON DELETE CASCADE)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_group_messages_groupId` ON `group_messages` (`groupId`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `group_deliveries` (`messageId` TEXT NOT NULL, `contactId` TEXT NOT NULL, `groupId` TEXT NOT NULL, `kind` TEXT NOT NULL, " +
                        "`state` TEXT NOT NULL, `attempts` INTEGER NOT NULL, `nextAttemptAt` INTEGER NOT NULL, `lastError` TEXT, " +
                        "`hop` INTEGER NOT NULL, `targeted` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`messageId`, `contactId`), " +
                        "FOREIGN KEY(`groupId`) REFERENCES `groups`(`groupId`) ON UPDATE NO ACTION ON DELETE CASCADE, " +
                        "FOREIGN KEY(`contactId`) REFERENCES `contacts`(`localId`) ON UPDATE NO ACTION ON DELETE CASCADE)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_group_deliveries_groupId` ON `group_deliveries` (`groupId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_group_deliveries_contactId` ON `group_deliveries` (`contactId`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `group_invites` (`groupId` TEXT NOT NULL, `creatorContactId` TEXT NOT NULL, `groupName` TEXT NOT NULL, " +
                        "`receivedAt` INTEGER NOT NULL, PRIMARY KEY(`groupId`))"
                )
            }
        }

        /** v11 -> v12 (L10): счётчик непрочитанных у групп — группы показываются в общем списке чатов с тем же бейджем, что у личных. */
        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `groups` ADD COLUMN `unreadCount` INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * Пароль БД — случайный ключ, сгенерированный один раз и хранящийся
         * в [com.ramka.crypto.securestorage.SecureKeyStore] (вызывающая сторона
         * передаёт его сюда, чтобы storage-модуль не зависел от crypto напрямую).
         */
        fun build(context: Context, passphrase: ByteArray): RamkaDatabase {
            val factory = SupportFactory(passphrase)
            return Room.databaseBuilder(context, RamkaDatabase::class.java, "ramka.db")
                .openHelperFactory(factory)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12)
                .build()
        }
    }
}
