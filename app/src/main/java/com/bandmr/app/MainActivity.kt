package com.bandmr.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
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
import com.bandmr.app.ui.chords.ChordChartScreen
import com.bandmr.app.ui.chords.isChordLandscapeSplit
import com.bandmr.app.ui.components.BrandMark
import com.bandmr.app.ui.components.DesignPicker
import com.bandmr.app.ui.library.LibraryScreen
import com.bandmr.app.ui.player.PlayerScreen
import com.bandmr.app.ui.settings.LicensesScreen
import com.bandmr.app.ui.settings.SettingsScreen
import com.bandmr.app.ui.theme.BandMrTheme
import com.bandmr.app.ui.theme.LocalAppDesign
import com.bandmr.app.ui.theme.designIsDark
import com.bandmr.app.ui.theme.startingTheme
import com.bandmr.app.ui.tuner.TunerScreen
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private var sharedText by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        // 시작 화면은 프로세스가 뜨기 전에 그려진다. 여기서 기본 테마로 한 번 그리면 저장 테마로 바뀌며 깜빡인다.
        val initialDesign = Locator.settings.startupDesign()
        setTheme(initialDesign.startingTheme())
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        splashScreen.setSplashScreenTheme(initialDesign.startingTheme())
        Locator.librarySongs()
        // 되살아난 액티비티는 이미 처리한 공유 인텐트를 다시 들고 온다.
        if (savedInstanceState == null) acceptShare(intent)
        setContent {
            val design by Locator.settings.design.collectAsState(initial = initialDesign)
            val dark = designIsDark(design, isSystemInDarkTheme())
            // enableEdgeToEdge는 회전처럼 설정이 바뀔 때마다 시스템 밤낮으로 아이콘을 다시 깐다.
            SideEffect { applySystemBarIcons(dark) }
            BandMrTheme(design) {
                BandMrNav(
                    sharedText = sharedText,
                    onSharedTextConsumed = { sharedText = null },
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        acceptShare(intent)
    }

    /** 다른 앱이 공유한 글을 받는다. 최근 앱 목록에서 다시 연 인텐트는 이미 처리한 공유라 버린다. */
    private fun acceptShare(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND) return
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        sharedText = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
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
private fun BandMrNav(
    sharedText: String?,
    onSharedTextConsumed: () -> Unit,
    onDesignSelected: (AppDesign) -> Unit,
) {
    val design = LocalAppDesign.current
    var showDesigns by remember { mutableStateOf(false) }
    val nav = rememberNavController()
    val backStack by nav.currentBackStackEntryAsState()
    val route = backStack?.destination?.route ?: "library"

    // 공유로 받은 링크는 라이브러리의 곡 추가 창에서 처리한다.
    LaunchedEffect(sharedText) {
        if (sharedText != null && route != "library") nav.popBackStack("library", inclusive = false)
    }

    val title = when {
        route.startsWith("player/") -> "연습 스튜디오"
        route.startsWith("chords/") -> "코드 악보"
        route == "tuner" -> "튜너"
        route == "settings" -> "설정"
        route == "licenses" -> "오픈소스 라이선스"
        else -> "밴드 MR"
    }

    val config = LocalConfiguration.current
    val hideTopBar = route.startsWith("chords/") && isChordLandscapeSplit(config)
    // NavHost 빌더 람다가 바뀌는 상태(화면 방향·공유 텍스트)를 직접 캡처하면
    // 그래프가 재생성되어 백스택이 라이브러리로 초기화된다.
    val sharedTextState = rememberUpdatedState(sharedText)
    val onSharedTextConsumedState = rememberUpdatedState(onSharedTextConsumed)

    // 코드 악보↔튜너 크로스페이드 전환 시 서로의 onDispose가 keepScreenOn을 덮어쓰지 않도록
    // 현재 라우트 기준으로 한 곳에서만 화면 꺼짐 방지를 관리한다.
    val keepScreenOn = route.startsWith("chords/") || route == "tuner"
    val view = LocalView.current
    DisposableEffect(view, keepScreenOn) {
        view.keepScreenOn = keepScreenOn
        onDispose { view.keepScreenOn = false }
    }

    Scaffold(
        contentWindowInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout),
        topBar = {
            if (!hideTopBar) {
                TopAppBar(
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (route == "library") BrandMark()
                            Text(title, style = MaterialTheme.typography.titleMedium)
                        }
                    },
                    windowInsets = TopAppBarDefaults.windowInsets.union(
                        WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top),
                    ),
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                    navigationIcon = {
                        if (route != "library") {
                            IconButton(onClick = { nav.navigateUp() }) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "뒤로")
                            }
                        }
                    },
                    actions = {
                        if (route != "tuner") {
                            TextButton(onClick = { nav.navigate("tuner") { launchSingleTop = true } }) {
                                Text("튜너")
                            }
                        }
                        TextButton(onClick = { showDesigns = true }) { Text("테마") }
                        if (route != "settings" && route != "licenses") {
                            IconButton(onClick = { nav.navigate("settings") { launchSingleTop = true } }) {
                                Icon(Icons.Default.Settings, contentDescription = "설정")
                            }
                        }
                    },
                )
            }
        },
    ) { padding ->
        NavHost(
            navController = nav,
            startDestination = "library",
            modifier = Modifier.padding(padding).consumeWindowInsets(padding),
        ) {
            composable("library") {
                LibraryScreen(
                    sharedText = sharedTextState.value,
                    onSharedTextConsumed = { onSharedTextConsumedState.value() },
                    onOpenSong = { id -> nav.navigate("player/$id") { launchSingleTop = true } },
                )
            }
            composable(
                "player/{songId}",
                arguments = listOf(navArgument("songId") { type = NavType.LongType }),
            ) { entry ->
                val songId = entry.arguments?.getLong("songId") ?: 0L
                PlayerScreen(
                    songId = songId,
                    onLibrary = { nav.popBackStack("library", inclusive = false) },
                    onOpenChords = { nav.navigate("chords/$songId") { launchSingleTop = true } },
                    onOpenSettings = { nav.navigate("settings") { launchSingleTop = true } },
                )
            }
            composable(
                "chords/{songId}",
                arguments = listOf(navArgument("songId") { type = NavType.LongType }),
            ) { entry ->
                val songId = entry.arguments?.getLong("songId") ?: 0L
                ChordChartScreen(
                    songId = songId,
                    onBack = { nav.navigateUp() },
                )
            }
            composable("tuner") {
                TunerScreen()
            }
            composable("settings") {
                SettingsScreen(onOpenLicenses = { nav.navigate("licenses") { launchSingleTop = true } })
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
