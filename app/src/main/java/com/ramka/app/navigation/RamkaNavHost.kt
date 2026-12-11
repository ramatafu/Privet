package com.ramka.app.navigation

import androidx.compose.runtime.Composable
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.ramka.app.BuildConfig
import com.ramka.app.ui.about.AboutScreen
import com.ramka.app.ui.groups.GroupCreateScreen
import com.ramka.app.ui.groups.GroupInfoScreen
import com.ramka.app.ui.groups.GroupScreen
import com.ramka.app.ui.radio.RadioScreen
import com.ramka.app.ui.radio.BlePhoneScreen
import com.ramka.app.ui.radio.TcpNodeScreen
import com.ramka.app.ui.chat.ChatScreen
import com.ramka.app.ui.contacts.ContactsScreen
import com.ramka.app.ui.qr.QrScreen
import com.ramka.app.ui.settings.GeneralSettingsScreen
import com.ramka.app.ui.settings.SettingsScreen

object Routes {
    const val CONTACTS = "contacts"
    const val CHAT = "chat/{contactId}"
    const val QR = "qr"
    const val SETTINGS = "settings"
    const val GENERAL_SETTINGS = "general_settings"
    const val ABOUT = "about"
    const val GROUP_CREATE = "group_create"
    const val GROUP_INFO = "group_info/{groupId}" // экран «О группе» (кнопка «i» в шапке чата группы)
    const val GROUP = "group/{groupId}"
    const val RADIO = "radio" // только debug-сборка
    const val RADIO_WIFI = "radio_wifi" // только debug-сборка: «Подключить ноду (Wi-Fi)»
    const val RADIO_BLE_PHONE = "radio_ble_phone" // только debug-сборка: «Подключить телефон (BLE)»

    fun chat(contactId: String) = "chat/$contactId"
    fun group(groupId: String) = "group/$groupId"
    fun groupInfo(groupId: String) = "group_info/$groupId"

}

@Composable
fun RamkaNavHost() {
    val navController = rememberNavController()

    NavHost(navController = navController, startDestination = Routes.CONTACTS) {
        composable(Routes.CONTACTS) {
            ContactsScreen(
                onOpenChat = { contactId -> navController.navigate(Routes.chat(contactId)) },
                onAddContact = { navController.navigate(Routes.QR) },
                onCreateGroup = { navController.navigate(Routes.GROUP_CREATE) },
                onOpenGroup = { id -> navController.navigate(Routes.group(id)) },
                onOpenSettings = { navController.navigate(Routes.SETTINGS) }
            )
        }
        composable(
            route = Routes.CHAT,
            arguments = listOf(navArgument("contactId") { type = NavType.StringType })
        ) { backStackEntry ->
            val contactId = backStackEntry.arguments?.getString("contactId").orEmpty()
            ChatScreen(
                contactId = contactId,
                onBack = { navController.popBackStack() }
            )
        }
        composable(Routes.GROUP_CREATE) {
            GroupCreateScreen(
                onBack = { navController.popBackStack() },
                onCreated = { id -> navController.navigate(Routes.group(id)) { popUpTo(Routes.GROUP_CREATE) { inclusive = true } } }
            )
        }
        composable(Routes.GROUP, arguments = listOf(navArgument("groupId") { type = NavType.StringType })) {
            GroupScreen(
                onBack = { navController.popBackStack() },
                onOpenInfo = { id -> navController.navigate(Routes.groupInfo(id)) }
            )
        }
        composable(Routes.GROUP_INFO, arguments = listOf(navArgument("groupId") { type = NavType.StringType })) {
            GroupInfoScreen(
                onBack = { navController.popBackStack() },
                // После выхода из группы чат группы пропадает: возвращаемся в список чатов, а не в удалённый чат.
                onLeft = { navController.popBackStack(Routes.CONTACTS, inclusive = false) }
            )
        }
        composable(Routes.QR) {
            QrScreen(onDone = { navController.popBackStack() })
        }

        // --- ОБНОВЛЕННЫЙ ВЫЗОВ SettingsScreen ---
        composable(Routes.SETTINGS) {
            SettingsScreen(
                onBack = { navController.popBackStack() },
                onOpenGeneral = { navController.navigate(Routes.GENERAL_SETTINGS) },
                onOpenAbout = { navController.navigate(Routes.ABOUT) },
                onOpenRadio = if (BuildConfig.DEBUG) ({ navController.navigate(Routes.RADIO) }) else null
            )
        }

        composable(Routes.GENERAL_SETTINGS) {
            GeneralSettingsScreen(onBack = { navController.popBackStack() })
        }

        if (BuildConfig.DEBUG) {
            composable(Routes.RADIO) {
                RadioScreen(onBack = { navController.popBackStack() }, onOpenWifiNode = { navController.navigate(Routes.RADIO_WIFI) },
                    onOpenBlePhone = { navController.navigate(Routes.RADIO_BLE_PHONE) })
            }
            composable(Routes.RADIO_WIFI) { TcpNodeScreen(onBack = { navController.popBackStack() }) }
            composable(Routes.RADIO_BLE_PHONE) {
                BlePhoneScreen(onBack = { navController.popBackStack() }, onShowQr = { navController.navigate(Routes.QR) })
            }
        }

        composable(Routes.ABOUT) {
            AboutScreen(onBack = { navController.popBackStack() })
        }

    }
}