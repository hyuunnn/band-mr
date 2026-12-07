package com.bandmr.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.bandmr.app.data.AppDesign
import com.bandmr.app.rehearsal.roomHostSlot
import com.bandmr.app.ui.components.BrandMark
import com.bandmr.app.ui.components.DesignPicker
import com.bandmr.app.ui.library.LibraryScreen
import com.bandmr.app.ui.player.PlayerScreen
import com.bandmr.app.ui.rehearsal.RoomHostScreen
import com.bandmr.app.ui.rehearsal.RoomJoinScreen
import com.bandmr.app.ui.settings.LicensesScreen
import com.bandmr.app.ui.settings.SettingsScreen
import com.bandmr.app.ui.theme.BandMrTheme
import com.bandmr.app.ui.theme.LocalAppDesign
import com.bandmr.app.ui.theme.designIsDark
import com.bandmr.app.ui.theme.startingTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        // 시작 화면은 프로세스가 뜨기 전에 그려진다. 여기서 기본 테마로 한 번 그리면 저장 테마로 바뀌며 깜빡인다.
        val initialDesign = Locator.settings.startupDesign()
        setTheme(initialDesign.startingTheme())
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        splashScreen.setSplashScreenTheme(initialDesign.startingTheme())
        Locator.librarySongs()
        setContent {
            val design by Locator.settings.design.collectAsState(initial = initialDesign)
            val dark = designIsDark(design, isSystemInDarkTheme())
            // enableEdgeToEdge는 회전처럼 설정이 바뀔 때마다 시스템 밤낮으로 아이콘을 다시 깐다.
            SideEffect { applySystemBarIcons(dark) }
            BandMrTheme(design) {
                BandMrNav(
                    onDesignSelected = { selected ->
                        lifecycleScope.launch {
                            Locator.settings.setDesign(selected)
                            splashScreen.setSplashScreenTheme(selected.startingTheme())
                        }
                    },
                )
            }
        }
    }

    private fun applySystemBarIcons(dark: Boolean) {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BandMrNav(onDesignSelected: (AppDesign) -> Unit) {
    val design = LocalAppDesign.current
    var showDesigns by remember { mutableStateOf(false) }
    val nav = rememberNavController()
    val backStack by nav.currentBackStackEntryAsState()
    val route = backStack?.destination?.route ?: "library"
    val playerSongId = if (route == "player/{songId}") backStack?.arguments?.getLong("songId") else null
    val inRoom = route.startsWith("rehearsal/")

    val title = when {
        route.startsWith("player/") -> "연습 스튜디오"
        route == "rehearsal/host/{songId}" -> "합주방"
        route == "rehearsal/join" -> "합주방 참가"
        route == "settings" -> "설정"
        route == "licenses" -> "오픈소스 라이선스"
        else -> "밴드 MR"
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (route == "library") BrandMark()
                        Text(title, style = MaterialTheme.typography.titleMedium)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                navigationIcon = {
                    if (route != "library") {
                        IconButton(onClick = { nav.popBackStack() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "뒤로")
                        }
                    }
                },
                actions = {
                    if (route == "library") {
                        TextButton(onClick = { nav.navigate("rehearsal/join") { launchSingleTop = true } }) {
                            Text("합주방 참가")
                        }
                    } else if (playerSongId != null) {
                        val songs by Locator.librarySongState.collectAsState()
                        if (songs.any { it.id == playerSongId }) {
                            val hosting by roomHostSlot.status.collectAsState()
                            TextButton(
                                onClick = { nav.navigate("rehearsal/host/$playerSongId") { launchSingleTop = true } },
                                enabled = hosting == null,
                            ) {
                                Text("합주방 열기")
                            }
                        }
                    }
                    TextButton(onClick = { showDesigns = true }) { Text("테마") }
                    if (!inRoom && route != "settings" && route != "licenses") {
                        IconButton(onClick = { nav.navigate("settings") }) {
                            Icon(Icons.Default.Settings, contentDescription = "설정")
                        }
                    }
                },
            )
        },
    ) { padding ->
        NavHost(
            navController = nav,
            startDestination = "library",
            modifier = Modifier.padding(padding).consumeWindowInsets(padding),
        ) {
            composable("library") {
                LibraryScreen(onOpenSong = { id -> nav.navigate("player/$id") })
            }
            composable(
                "player/{songId}",
                arguments = listOf(navArgument("songId") { type = NavType.LongType }),
            ) { entry ->
                val songId = entry.arguments?.getLong("songId") ?: 0L
                PlayerScreen(
                    songId = songId,
                    onLibrary = { nav.popBackStack("library", inclusive = false) },
                )
            }
            composable(
                "rehearsal/host/{songId}",
                arguments = listOf(navArgument("songId") { type = NavType.LongType }),
            ) { entry ->
                if (backStack?.id == entry.id) {
                    RoomHostScreen(
                        songId = entry.arguments?.getLong("songId") ?: 0L,
                        isCurrent = { nav.currentBackStackEntry?.id == entry.id },
                        onLeave = { nav.popBackStack() },
                    )
                }
            }
            composable("rehearsal/join") { entry ->
                if (backStack?.id == entry.id) RoomJoinScreen(onLeave = { nav.popBackStack() })
            }
            composable("settings") {
                SettingsScreen(onOpenLicenses = { nav.navigate("licenses") })
            }
            composable("licenses") {
                LicensesScreen()
            }
        }
    }
    if (showDesigns) {
        DesignPicker(
            selectedDesign = design,
            onSelect = { selected ->
                onDesignSelected(selected)
                showDesigns = false
            },
            onDismiss = { showDesigns = false },
        )
    }
}
