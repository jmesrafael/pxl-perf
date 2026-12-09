package com.pixelperfect

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.pixelperfect.data.Status
import com.pixelperfect.ui.*

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        setContent { PixelPerfectTheme { AppNav() } }
        if (savedInstanceState == null) { handleShare(intent); handleOpenJob(intent) }
    }

    /** Tap on the "finished" notification: jump straight to that batch's results. */
    private fun handleOpenJob(intent: Intent?) {
        val id = intent?.getLongExtra(EXTRA_OPEN_JOB, -1L) ?: -1L
        if (id > 0) { viewModel.openJob.value = id; intent?.removeExtra(EXTRA_OPEN_JOB) }
    }

    companion object { const val EXTRA_OPEN_JOB = "openJob" }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShare(intent)
        handleOpenJob(intent)
    }

    /** Photos shared to PixelPerfect from the system Share sheet. */
    private fun handleShare(intent: Intent?) {
        if (intent == null) return
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return
        val uris = LinkedHashSet<Uri>()
        intent.clipData?.let { cd -> for (i in 0 until cd.itemCount) cd.getItemAt(i).uri?.let(uris::add) }
        @Suppress("DEPRECATION")
        if (intent.action == Intent.ACTION_SEND) {
            (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) else intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))?.let(uris::add)
        } else {
            (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java) else intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM))?.let(uris::addAll)
        }
        // mark consumed so a rotation / recreation does not add the photos twice
        intent.action = null
        if (uris.isNotEmpty()) viewModel.addShared(uris.toList())
    }

    private val viewModel: com.pixelperfect.ui.MainViewModel by viewModels()
}

@Composable
fun PixelPerfectTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = PpDark, shapes = PpShapes, content = content)
}

private val PpDark = darkColorScheme(
    primary = androidx.compose.ui.graphics.Color(0xFF7CB7FF), onPrimary = androidx.compose.ui.graphics.Color(0xFF00315C),
    primaryContainer = androidx.compose.ui.graphics.Color(0xFF1D4A7A), onPrimaryContainer = androidx.compose.ui.graphics.Color(0xFFD3E4FF),
    secondary = androidx.compose.ui.graphics.Color(0xFF9FD6C4), secondaryContainer = androidx.compose.ui.graphics.Color(0xFF254A40),
    background = androidx.compose.ui.graphics.Color(0xFF0E1116), onBackground = androidx.compose.ui.graphics.Color(0xFFE3E6EC),
    surface = androidx.compose.ui.graphics.Color(0xFF0E1116), onSurface = androidx.compose.ui.graphics.Color(0xFFE3E6EC),
    surfaceVariant = androidx.compose.ui.graphics.Color(0xFF1C2230), onSurfaceVariant = androidx.compose.ui.graphics.Color(0xFFB3BAC8),
    surfaceContainer = androidx.compose.ui.graphics.Color(0xFF151A23), surfaceContainerHigh = androidx.compose.ui.graphics.Color(0xFF1C2230),
    outline = androidx.compose.ui.graphics.Color(0xFF4A5366), error = androidx.compose.ui.graphics.Color(0xFFFF8A80),
)
private val PpShapes = Shapes(
    small = androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
    medium = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
    large = androidx.compose.foundation.shape.RoundedCornerShape(24.dp),
)

@Composable
fun AppNav() {
    val nav = rememberNavController()
    val vm: MainViewModel = viewModel()
    val openSel by vm.openSelection.collectAsState()
    val openJob by vm.openJob.collectAsState()
    LaunchedEffect(openJob) {
        openJob?.let { id ->
            nav.navigate("results/$id") { popUpTo("home") }
            vm.openJob.value = null
        }
    }
    LaunchedEffect(openSel) {
        if (openSel) {
            if (nav.currentDestination?.route != "select") nav.navigate("select") { launchSingleTop = true }
            vm.openSelection.value = false
        }
    }
    NavHost(nav, startDestination = "home") {
        composable("home") {
            HomeScreen(vm,
                onSelect = { nav.navigate("select") },
                onSettings = { nav.navigate("settings") },
                onOpenJob = { id, status ->
                    nav.navigate(if (status == Status.RUNNING || status == Status.QUEUED) "processing/$id" else "results/$id")
                })
        }
        composable("select") {
            SelectionScreen(vm, onBack = { nav.popBackStack() }, onCrop = { nav.navigate("crop/$it") }, onNext = { nav.navigate("options") })
        }
        composable("crop/{idx}", listOf(navArgument("idx") { type = NavType.IntType })) {
            CropScreen(vm, it.arguments!!.getInt("idx"), onClose = { nav.popBackStack() })
        }
        composable("options") {
            OptionsScreen(vm, startMode = true, onBack = { nav.popBackStack() }, onStarted = { id ->
                nav.navigate("processing/$id") { popUpTo("home") }
            })
        }
        composable("settings") { OptionsScreen(vm, startMode = false, onBack = { nav.popBackStack() }, onStarted = {}) }
        composable("processing/{id}", listOf(navArgument("id") { type = NavType.LongType })) {
            val id = it.arguments!!.getLong("id")
            ProcessingScreen(vm, id, onFinished = { nav.navigate("results/$id") { popUpTo("home") } }, onHome = { nav.popBackStack("home", false) })
        }
        composable("results/{id}", listOf(navArgument("id") { type = NavType.LongType })) {
            val id = it.arguments!!.getLong("id")
            ResultsScreen(vm, id, onBack = { nav.popBackStack("home", false) }, onCompare = { item -> nav.navigate("compare/$item") }, onRetry = { nav.navigate("processing/$id") { popUpTo("home") } })
        }
        composable("compare/{item}", listOf(navArgument("item") { type = NavType.LongType })) {
            CompareScreen(vm, it.arguments!!.getLong("item"), onBack = { nav.popBackStack() },
                onRedo = { id -> nav.navigate("processing/$id") { popUpTo("home") } })
        }
    }
}
