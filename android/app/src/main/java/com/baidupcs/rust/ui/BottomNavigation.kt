package com.baidupcs.rust.ui

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.baidupcs.rust.MainActivity
import com.baidupcs.rust.R
import com.baidupcs.rust.files.FilesActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.runtime.withFrameNanos
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.extended.Contacts
import top.yukonga.miuix.kmp.icon.extended.Home
import top.yukonga.miuix.kmp.icon.MiuixIcons

private const val TAB_TRANSITION_DURATION_MS = 200

/** Miuix app tabs and the shared expanding cloud-search control. */
object BottomNavigation {
    const val EXTRA_MY_TAB = "com.baidupcs.rust.extra.MY_TAB"
    const val EXTRA_WARMING_MY_PAGE = "com.baidupcs.rust.extra.WARMING_MY_PAGE"
    const val EXTRA_WARM_PAGE = "com.baidupcs.rust.extra.WARM_PAGE"
    const val EXTRA_SEARCH_QUERY = "com.baidupcs.rust.extra.SEARCH_QUERY"
    const val EXTRA_REVEAL_SEARCH = "com.baidupcs.rust.extra.REVEAL_SEARCH"

    private var lastQuery = ""

    /** Overlay navigation on a full-screen host so the IME can move search without moving the tabs. */
    fun wrapContent(
        activity: BaseActivity,
        content: View,
        selected: Int,
        initialQuery: String = "",
        revealSearchOnEntry: Boolean = false,
        homeOverlay: (@Composable BoxScope.() -> Unit)? = null,
        onSearchSubmit: (String) -> Unit = {},
    ): FrameLayout = FrameLayout(activity).apply {
        addView(
            content,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
                bottomMargin = activity.dp(64)
            },
        )
        addView(
            create(activity, selected, initialQuery, revealSearchOnEntry, homeOverlay, onSearchSubmit),
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
    }

    @OptIn(ExperimentalComposeUiApi::class)
    fun create(
        activity: BaseActivity,
        selected: Int,
        initialQuery: String = "",
        revealSearchOnEntry: Boolean = false,
        homeOverlay: (@Composable BoxScope.() -> Unit)? = null,
        onSearchSubmit: (String) -> Unit = {},
    ): ComposeView {
        activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        return ComposeView(activity).apply {
            isFocusableInTouchMode = true
            setContent {
                PcsMiuixTheme {
                    val focusRequester = remember { FocusRequester() }
                    val focusManager = LocalFocusManager.current
                    val keyboard = LocalSoftwareKeyboardController.current
                    val density = LocalDensity.current
                    val scope = rememberCoroutineScope()
                    // Compose receives the foreground window's live IME inset and synchronizes
                    // it with keyboard animation frames, so this follows any installed keyboard.
                    val imeBottomPx = WindowInsets.ime.getBottom(density)
                    val navBottomPx = WindowInsets.navigationBars.getBottom(density)
                    val imeVisible = imeBottomPx > 0
                    val imeLift = with(density) {
                        (imeBottomPx - navBottomPx).coerceAtLeast(0).toDp() + 8.dp
                    }
                    val screenWidth = with(density) {
                        activity.resources.displayMetrics.widthPixels.toDp()
                    }
                    var query by remember { mutableStateOf(initialQuery.ifBlank { lastQuery }) }
                    var expanded by remember { mutableStateOf(false) }
                    // Search belongs to the Files tab. It animates completely away before My
                    // opens, then returns as the collapsed pill when switching back to Files.
                    var searchVisible by remember {
                        mutableStateOf(selected == 0 && !revealSearchOnEntry)
                    }
                    var tabTransition by remember { mutableStateOf(false) }
                    var tabHideLift by remember { mutableStateOf((-14).dp) }
                    var shouldFocusSearch by remember { mutableStateOf(false) }
                    var imeWasVisible by remember { mutableStateOf(false) }
                    DisposableEffect(activity, selected) {
                        val observer = LifecycleEventObserver { _, event ->
                            if (event == Lifecycle.Event.ON_RESUME && selected == 0) {
                                // The Files Activity stays below My in the task. When Android
                                // returns to it, restore the collapsed search pill that was
                                // faded out for the tab transition.
                                tabTransition = false
                                tabHideLift = (-14).dp
                                searchVisible = true
                            }
                        }
                        activity.lifecycle.addObserver(observer)
                        onDispose { activity.lifecycle.removeObserver(observer) }
                    }
                    LaunchedEffect(revealSearchOnEntry) {
                        if (revealSearchOnEntry) {
                            searchVisible = true
                        }
                    }
                    LaunchedEffect(shouldFocusSearch, expanded) {
                        if (shouldFocusSearch && expanded) {
                            delay(70)
                            runCatching { focusRequester.requestFocus() }
                            keyboard?.show()
                            shouldFocusSearch = false
                        }
                    }
                    LaunchedEffect(imeVisible, expanded) {
                        if (!expanded) {
                            imeWasVisible = false
                        } else if (imeVisible) {
                            imeWasVisible = true
                        } else if (imeWasVisible) {
                            imeWasVisible = false
                            expanded = false
                            shouldFocusSearch = false
                            focusManager.clearFocus()
                        }
                    }
                    BackHandler(enabled = expanded && !imeVisible) {
                        expanded = false
                        focusManager.clearFocus()
                    }

                    fun collapseThen(hideSearch: Boolean, action: () -> Unit) {
                        val wasExpanded = expanded
                        if (hideSearch) {
                            tabHideLift = when {
                                wasExpanded && imeVisible -> -imeLift
                                wasExpanded -> (-67).dp
                                else -> (-14).dp
                            }
                            tabTransition = true
                            searchVisible = false
                        }
                        expanded = false
                        shouldFocusSearch = false
                        keyboard?.hide()
                        focusManager.clearFocus()
                        scope.launch {
                            if (hideSearch) {
                                // Let Compose commit the first frame of the shrink/fade before
                                // the Activity transition starts; both animations then run together.
                                withFrameNanos { }
                            } else {
                                delay(TAB_TRANSITION_DURATION_MS.toLong())
                            }
                            action()
                        }
                    }

                    fun submitSearch() {
                        val value = query.trim()
                        if (value.isEmpty()) {
                            activity.toast("关键词不能为空")
                            return
                        }
                        lastQuery = value
                        collapseThen(hideSearch = false) {
                            if (selected == 1) activity.openFilesForSearch(value)
                            else onSearchSubmit(value)
                        }
                    }

                    Box(modifier = Modifier.fillMaxSize()) {
                        val pillWidth by animateDpAsState(
                            targetValue = when {
                                !searchVisible -> 0.dp
                                expanded -> screenWidth * 0.85f
                                else -> screenWidth * 0.30f
                            },
                            animationSpec = tween(TAB_TRANSITION_DURATION_MS, easing = FastOutSlowInEasing),
                            label = "search-pill-width",
                        )
                        val pillHeight by animateDpAsState(
                            targetValue = when {
                                !searchVisible -> 0.dp
                                expanded -> 50.dp
                                else -> 44.dp
                            },
                            animationSpec = tween(TAB_TRANSITION_DURATION_MS, easing = FastOutSlowInEasing),
                            label = "search-pill-height",
                        )
                        val pillAlpha by animateFloatAsState(
                            targetValue = if (searchVisible) 1f else 0f,
                            animationSpec = tween(TAB_TRANSITION_DURATION_MS, easing = LinearEasing),
                            label = "search-pill-alpha",
                        )
                        val targetPillLift = when {
                            tabTransition -> tabHideLift
                            expanded && imeVisible -> -imeLift
                            expanded -> (-67).dp
                            else -> (-14).dp
                        }
                        val animatedPillLift by animateDpAsState(
                            targetValue = targetPillLift,
                            animationSpec = tween(TAB_TRANSITION_DURATION_MS, easing = FastOutSlowInEasing),
                            label = "search-pill-lift",
                        )
                        // IME insets already carry the keyboard's own animated frames. Follow
                        // them directly; use Compose animation for tab and search transitions.
                        val pillLift = if (expanded && imeVisible && !tabTransition) -imeLift else animatedPillLift
                        val searchSlotWidth = screenWidth * 0.30f
                        // Keep the same floating bar footprint on both tabs. Hiding the
                        // search pill on My must not make the navigation jump or contract.
                        val floatingBarWidth = searchSlotWidth + 128.dp
                        val openHome = {
                            if (selected != 0) {
                                val navigate = {
                                    activity.openTab(FilesActivity::class.java, false, selected)
                                }
                                if (searchVisible) collapseThen(hideSearch = true, action = navigate) else navigate()
                            }
                        }
                        val openMy = {
                            if (selected != 1) {
                                val navigate = {
                                    activity.openTab(MainActivity::class.java, true, selected)
                                }
                                if (searchVisible) collapseThen(hideSearch = true, action = navigate) else navigate()
                            }
                        }

                        Row(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 8.dp)
                                .width(floatingBarWidth)
                                .height(56.dp)
                                .shadow(8.dp, RoundedCornerShape(32.dp))
                                .clip(RoundedCornerShape(32.dp))
                                .background(Color(0xFFFAFAFA))
                                .padding(horizontal = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            FloatingTabButton(MiuixIcons.Home, "首页", selected == 0, openHome)
                            if (searchVisible) Spacer(Modifier.width(searchSlotWidth))
                            FloatingTabButton(MiuixIcons.Contacts, "我的", selected == 1, openMy)
                        }

                        Row(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .offset(y = pillLift)
                                .width(pillWidth)
                                .height(pillHeight)
                                .clip(CircleShape)
                                .background(Color(0xFFF0F0F0))
                                .graphicsLayer { alpha = pillAlpha }
                                .then(
                                    if (expanded || !searchVisible) Modifier else Modifier
                                        .clickable {
                                            expanded = true
                                            shouldFocusSearch = true
                                        }
                                        .semantics { contentDescription = "搜索网盘文件" },
                                )
                                .padding(horizontal = if (expanded) 16.dp else 0.dp),
                            horizontalArrangement = if (expanded) Arrangement.Start else Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (expanded) {
                                BasicTextField(
                                    value = query,
                                    onValueChange = {
                                        query = it
                                        lastQuery = it
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .focusRequester(focusRequester)
                                        .semantics { contentDescription = "搜索网盘文件" },
                                    singleLine = true,
                                    textStyle = TextStyle(color = Color(0xFF202124), fontSize = 16.sp),
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Text,
                                        imeAction = ImeAction.Search,
                                    ),
                                    keyboardActions = KeyboardActions(onSearch = { submitSearch() }),
                                    decorationBox = { innerTextField ->
                                        Box {
                                            if (query.isEmpty()) {
                                                Text(
                                                    "搜索网盘文件",
                                                    color = Color(0xFF888888),
                                                    fontSize = 15.sp,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                            innerTextField()
                                        }
                                    },
                                )
                                Text(
                                    "搜索",
                                    color = Color(0xFF386BDB),
                                    fontSize = 14.sp,
                                    modifier = Modifier
                                        .padding(start = 12.dp)
                                        .clickable { submitSearch() },
                                )
                            } else {
                                Text(
                                    "搜索",
                                    color = Color(0xFF666666),
                                    fontSize = 15.sp,
                                )
                            }
                        }

                        homeOverlay?.invoke(this)
                    }
                }
            }
        }
    }

    private fun BaseActivity.openTab(destination: Class<*>, myTab: Boolean, selected: Int) {
        if ((selected == 1) == myTab) return
        val intent = Intent(this, destination).apply {
            addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (myTab) {
                putExtra(EXTRA_MY_TAB, true)
            } else if (selected == 1) {
                // Returning from My reveals the collapsed search pill without opening the IME.
                putExtra(EXTRA_REVEAL_SEARCH, true)
            }
        }
        startActivity(intent)
        @Suppress("DEPRECATION")
        overridePendingTransition(R.anim.tab_enter, R.anim.tab_exit)
    }

    private fun BaseActivity.openFilesForSearch(query: String) {
        val intent = Intent(this, FilesActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(EXTRA_SEARCH_QUERY, query)
        }
        startActivity(intent)
        @Suppress("DEPRECATION")
        overridePendingTransition(R.anim.tab_enter, R.anim.tab_exit)
    }
}

@Composable
private fun FloatingTabButton(
    icon: ImageVector,
    description: String,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(48.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .semantics {
                contentDescription = description
                role = Role.Tab
                selected = isSelected
            },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = rememberVectorPainter(icon),
            contentDescription = null,
            modifier = Modifier.size(24.dp),
            colorFilter = ColorFilter.tint(
                if (isSelected) Color(0xFF202124) else Color(0xFF8A8A8A),
            ),
        )
    }
}

