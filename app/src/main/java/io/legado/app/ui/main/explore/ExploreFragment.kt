package io.legado.app.ui.main.explore

import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.SubMenu
import android.view.View
import android.view.ViewConfiguration
import androidx.appcompat.widget.SearchView
import androidx.core.view.isGone
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.flexbox.FlexboxLayout
import io.legado.app.R
import io.legado.app.base.VMBaseFragment
import io.legado.app.constant.AppLog
import io.legado.app.data.AppDatabase
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.databinding.FragmentExploreBinding
import io.legado.app.databinding.ItemFilletTextBinding
import io.legado.app.databinding.PackItemExploreBarBinding
import io.legado.app.help.config.AppConfig
import io.legado.app.help.pack.PackUiBarEntry
import io.legado.app.help.pack.PackUiBarParse
import io.legado.app.help.pack.PackUiMountObserver
import io.legado.app.help.pack.PackUiMounts
import io.legado.app.help.pack.parsePackUiBarEntries
import io.legado.app.lib.dialogs.alert
import io.legado.app.lib.theme.primaryColor
import io.legado.app.lib.theme.primaryTextColor
import io.legado.app.ui.book.explore.ExploreShowActivity
import io.legado.app.ui.book.search.SearchActivity
import io.legado.app.ui.book.source.edit.BookSourceEditActivity
import io.legado.app.ui.book.source.manage.BookSourceActivity
import io.legado.app.ui.main.MainFragmentInterface
import io.legado.app.ui.pack.PackPagesActivity
import io.legado.app.utils.applyTint
import io.legado.app.utils.flowWithLifecycleAndDatabaseChange
import io.legado.app.utils.gone
import io.legado.app.utils.setEdgeEffectColor
import io.legado.app.utils.startActivity
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.transaction
import io.legado.app.utils.viewbindingdelegate.viewBinding
import io.legado.app.utils.visible
import io.legado.pack.api.PackUiKind
import io.legado.pack.api.PackUiSpec
import io.legado.pack.registry.PackUiEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch

private const val GROUP_QUERY_PREFIX = "group:"

internal fun exploreGroupFromQuery(query: CharSequence?): String? {
    return query?.toString()
        ?.takeIf { it.startsWith(GROUP_QUERY_PREFIX) }
        ?.removePrefix(GROUP_QUERY_PREFIX)
}

internal fun isExploreAllQuery(query: CharSequence?): Boolean =
    exploreGroupFromQuery(query) == null

internal fun exploreScrollState(
    pending: Pair<Int, Int>?,
    position: Int,
    currentTop: Int?,
): Pair<Pair<Int, Int>?, Int> {
    val offset = pending?.takeIf { it.first == position }?.second ?: currentTop ?: 0
    val nextPending: Pair<Int, Int>? = if (pending?.first == position) null else position to offset
    return nextPending to offset
}

internal fun selectedExploreGroup(
    query: CharSequence?,
    groups: Set<String>
): String? = exploreGroupFromQuery(query)?.takeIf(groups::contains)

/**
 * 发现界面
 */
class ExploreFragment() : VMBaseFragment<ExploreViewModel>(R.layout.fragment_explore),
    MainFragmentInterface,
    ExploreAdapter.CallBack {

    constructor(position: Int) : this() {
        val bundle = Bundle()
        bundle.putInt("position", position)
        arguments = bundle
    }

    override val position: Int? get() = arguments?.getInt("position")

    override val viewModel by viewModels<ExploreViewModel>()
    private val binding by viewBinding(FragmentExploreBinding::bind)
    private val adapter by lazy { ExploreAdapter(requireContext(), this) }
    private val linearLayoutManager by lazy { LinearLayoutManager(context) }
    private val searchView: SearchView by lazy {
        binding.titleBar.findViewById(R.id.search_view)
    }
    private val diffItemCallBack = ExploreDiffItemCallBack()
    private val groups = linkedSetOf<String>()
    private var exploreFlowJob: Job? = null
    private var groupsMenu: SubMenu? = null
    private var pendingExploreScroll: Pair<Int, Int>? = null
    private var packBarsJob: Job? = null

    /**
     * 栏位渲染版本，绑定当前 View: 只在栏数据成功渲染到 View 上之后记录,
     * onDestroyView 即作废。加载随 View 生命周期取消时不记录, 新 View
     * 总会重新加载, 不会因注册版本未变而永久跳过。
     */
    private var packBarsVersion: Long = Long.MIN_VALUE

    /** 当前已渲染到容器的栏视图（按渲染时的注册条目索引），用于快照变化时先撤下失效栏。 */
    private val renderedPackBars = linkedMapOf<PackUiEntry, View>()

    /** 先同步撤销失效栏，再异步取数；代次校验防止旧刷新写回已撤下的栏。 */
    private val packBarsLoader by lazy {
        PackExploreBarsLoader(
            loadEntries = ::loadBarEntries,
            withdraw = ::withdrawPackBars,
            render = ::renderPackBars,
        )
    }

    /** 注册快照即时刷新: 后台导入/停用/卸载不经过 onResume 也要重算栏位。 */
    private val packBarsChangedListener = {
        if (view != null) upPackBarsIfStale()
    }

    override fun onFragmentCreated(view: View, savedInstanceState: Bundle?) {
        setSupportToolbar(binding.titleBar.toolbar)
        initSearchView()
        initRecyclerView()
        initGroupData()
        upExploreData()
        PackUiMountObserver.addListener(packBarsChangedListener)
    }

    override fun onCompatCreateOptionsMenu(menu: Menu) {
        super.onCompatCreateOptionsMenu(menu)
        menuInflater.inflate(R.menu.main_explore, menu)
        groupsMenu = menu.findItem(R.id.menu_group)?.subMenu
        upGroupsMenu()
    }

    private fun initSearchView() {
        searchView.applyTint(primaryTextColor)
        searchView.isSubmitButtonEnabled = true
        searchView.queryHint = getString(R.string.screen_find)
        searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean {
                return false
            }

            override fun onQueryTextChange(newText: String?): Boolean {
                upExploreData(newText)
                updateGroupsMenuChecks(newText)
                return false
            }
        })
    }

    private fun initRecyclerView() {
        binding.rvFind.setEdgeEffectColor(primaryColor)
        binding.rvFind.layoutManager = linearLayoutManager
        // Category height changes immediately; moving the following rows would overlap it.
        binding.rvFind.itemAnimator = null
        binding.rvFind.adapter = adapter
        binding.fastScroller.attachRecyclerView(binding.rvFind)
        upFastScrollerBar()
        adapter.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {

            override fun onItemRangeInserted(positionStart: Int, itemCount: Int) {
                super.onItemRangeInserted(positionStart, itemCount)
                if (positionStart == 0) {
                    binding.rvFind.scrollToPosition(0)
                }
            }
        })
    }

    private fun upFastScrollerBar() {
        val show = AppConfig.showDiscoveryFastScroller
        binding.fastScroller.isEnabled = show
        binding.rvFind.scrollBarSize = if (show) {
            0
        } else {
            ViewConfiguration.get(requireContext()).scaledScrollBarSize
        }
    }

    private fun initGroupData() {
        viewLifecycleOwner.lifecycleScope.launch {
            appDb.bookSourceDao.flowExploreGroups()
                .flowWithLifecycleAndDatabaseChange(
                    viewLifecycleOwner.lifecycle,
                    Lifecycle.State.RESUMED,
                    AppDatabase.BOOK_SOURCE_TABLE_NAME
                )
                .conflate()
                .distinctUntilChanged()
                .collect {
                    groups.clear()
                    groups.addAll(it)
                    upGroupsMenu(resetMissingGroup = true)
                    delay(500)
                }
        }
    }

    private fun upExploreData(searchKey: String? = null) {
        exploreFlowJob?.cancel()
        exploreFlowJob = viewLifecycleOwner.lifecycleScope.launch {
            val selectedGroup = exploreGroupFromQuery(searchKey)
            when {
                searchKey.isNullOrBlank() -> {
                    appDb.bookSourceDao.flowExplore()
                }

                selectedGroup != null -> {
                    appDb.bookSourceDao.flowGroupExplore(selectedGroup)
                }

                else -> {
                    appDb.bookSourceDao.flowExplore(searchKey)
                }
            }.flowWithLifecycleAndDatabaseChange(
                viewLifecycleOwner.lifecycle,
                Lifecycle.State.RESUMED,
                AppDatabase.BOOK_SOURCE_TABLE_NAME
            ).catch {
                AppLog.put("发现界面更新数据出错", it)
            }.conflate().flowOn(IO).collect {
                binding.tvEmptyMsg.isGone = it.isNotEmpty() || searchView.query.isNotEmpty()
                adapter.setItems(it, diffItemCallBack)
                delay(500)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        upFastScrollerBar()
        adapter.upResumed(true)
        upPackBarsIfStale()
    }

    /**
     * 扩展包栏位按注册快照版本驱动: 导入/启停/卸载使版本变化时才重建,
     * 版本未变的常规恢复不重复调用包命令。首次进入触发一次仅元数据的
     * manager 初始化(PackUiMounts.awaitSnapshot); 无包快速路径跳过 manager
     * 构造, 不做目录扫描, 未装扩展的发现页与原版一致。
     *
     * 撤销与取数解耦: 收到已发布快照时先同步撤下失效栏(不执行包代码),
     * 再异步为仍有效的栏取数; 因此卸载 A 不会因为 B 的命令慢或超时而被
     * 推迟。版本只在最新代次成功渲染到当前 View 之后记录; 加载随 View
     * 销毁取消时不记录, 新 View 重新加载。
     */
    private fun upPackBarsIfStale() {
        if (view == null) return
        val published = PackUiMounts.snapshot()
        if (published.version == packBarsVersion) return
        val token = packBarsLoader.withdrawStale(published.byKind(PackUiKind.BAR))
        packBarsJob?.cancel()
        packBarsJob = viewLifecycleOwner.lifecycleScope.launch {
            val snapshot = PackUiMounts.awaitSnapshot()
            if (view == null) return@launch
            if (packBarsLoader.loadAndRender(snapshot.byKind(PackUiKind.BAR), token)) {
                packBarsVersion = snapshot.version
            }
        }
    }

    /** 栏数据由包命令提供, 调用一律携带快照里的 PackRef 做准入。 */
    private suspend fun loadBarEntries(bar: PackUiEntry): PackUiBarParse {
        val spec = bar.spec as? PackUiSpec.Bar
            ?: return PackUiBarParse.Invalid("栏声明无效")
        val result = PackUiMounts.invokeHostCommand(bar, spec.command, "{}")
        if (result.isError) {
            return PackUiBarParse.Invalid("[${result.code}] ${result.message ?: spec.title}")
        }
        return parsePackUiBarEntries(result.dataJson)
    }

    /**
     * 快照变化时同步撤下失效栏: 只移除视图, 不调用包命令, 不等待其他
     * 栏取数。容器清空时立即收起, 与未安装扩展包的原版布局一致。
     */
    private fun withdrawPackBars(stale: List<PackUiEntry>) {
        val container = binding.llPackBars
        stale.forEach { entry ->
            renderedPackBars.remove(entry)?.let(container::removeView)
        }
        if (renderedPackBars.isEmpty()) {
            container.gone()
        }
    }

    /** 声明式渲染: 无栏时容器收起, 布局与未安装扩展包的原版一致。 */
    private fun renderPackBars(bars: List<Pair<PackUiEntry, PackUiBarParse>>) {
        val container = binding.llPackBars
        container.removeAllViews()
        renderedPackBars.clear()
        if (bars.isEmpty()) {
            container.gone()
            return
        }
        container.visible()
        bars.forEach { (entry, parsed) ->
            val spec = entry.spec as? PackUiSpec.Bar ?: return@forEach
            val barBinding = PackItemExploreBarBinding.inflate(
                layoutInflater, container, true
            )
            renderedPackBars[entry] = barBinding.root
            barBinding.tvBarTitle.text = spec.title
            when (parsed) {
                is PackUiBarParse.Entries -> parsed.entries.forEach { barEntry ->
                    addBarEntryChip(barBinding.flexboxEntries, entry, barEntry)
                }

                is PackUiBarParse.Invalid -> addBarErrorChip(
                    barBinding.flexboxEntries, parsed.message
                )
            }
        }
    }

    private fun addBarEntryChip(
        flexbox: FlexboxLayout,
        packEntry: PackUiEntry,
        barEntry: PackUiBarEntry,
    ) {
        val chipBinding = ItemFilletTextBinding.inflate(layoutInflater, flexbox, true)
        chipBinding.root.text = barEntry.title
        val targetPage = barEntry.page
        if (barEntry.valid && targetPage != null) {
            // 以渲染栏时的 PackRef 校验目标页面: 包升级/重装(ref 变化)后旧
            // 条目点击被拒绝, 不重定向到新注册
            chipBinding.root.setOnClickListener {
                val mountRef = targetPage
                    ?.let { PackPagesActivity.barTargetMountRef(packEntry, it) }
                if (mountRef != null) {
                    PackPagesActivity.open(requireContext(), mountRef)
                } else {
                    toastOnUi(R.string.pack_ui_mount_missing)
                }
            }
        } else {
            // 无效条目不静默丢弃: 半透明呈现, 点击弹出红牌提示
            chipBinding.root.alpha = 0.5f
            chipBinding.root.setOnClickListener {
                toastOnUi(R.string.pack_ui_bar_entry_invalid)
            }
        }
    }

    private fun addBarErrorChip(flexbox: FlexboxLayout, message: String) {
        val chipBinding = ItemFilletTextBinding.inflate(layoutInflater, flexbox, true)
        chipBinding.root.text = message
        chipBinding.root.setTextColor(requireContext().getColor(R.color.error))
        chipBinding.root.isEnabled = false
    }

    override fun onPause() {
        adapter.upResumed(false)
        searchView.clearFocus()
        adapter.onPause()
        super.onPause()
    }

    override fun onDestroyView() {
        // 栏位版本与已渲染记录绑定 View 生命周期: 旧记录作废, 新 View 必须
        // 重新加载渲染; 监听器随 View 注销, 重建时 onFragmentCreated 再注册
        packBarsVersion = Long.MIN_VALUE
        packBarsJob = null
        packBarsLoader.reset()
        renderedPackBars.clear()
        PackUiMountObserver.removeListener(packBarsChangedListener)
        binding.fastScroller.detachRecyclerView()
        super.onDestroyView()
    }

    private fun upGroupsMenu(resetMissingGroup: Boolean = false) {
        val subMenu = groupsMenu ?: return
        val requestedGroup = exploreGroupFromQuery(searchView.query)
        if (resetMissingGroup && requestedGroup != null && requestedGroup !in groups) {
            searchView.setQuery("", false)
        }
        subMenu.transaction { menu ->
            menu.removeGroup(R.id.menu_group_text)
            menu.add(
                R.id.menu_group_text,
                R.id.menu_group_all,
                Menu.NONE,
                R.string.all_source
            )
            groups.forEach { group ->
                menu.add(R.id.menu_group_text, Menu.NONE, Menu.NONE, group)
            }
            menu.setGroupCheckable(R.id.menu_group_text, true, true)
        }
        updateGroupsMenuChecks()
    }

    private fun updateGroupsMenuChecks(query: CharSequence? = searchView.query) {
        val selectedGroup = selectedExploreGroup(query, groups)
        groupsMenu?.transaction { menu ->
            menu.setGroupCheckable(R.id.menu_group_text, true, false)
            for (index in 0 until menu.size()) {
                val item = menu.getItem(index)
                if (item.groupId != R.id.menu_group_text) continue
                item.isChecked = if (item.itemId == R.id.menu_group_all) {
                    isExploreAllQuery(query)
                } else {
                    item.title.toString() == selectedGroup
                }
            }
            menu.setGroupCheckable(R.id.menu_group_text, true, true)
        }
    }

    override val scope: CoroutineScope
        get() = viewLifecycleOwner.lifecycleScope

    override fun onCompatOptionsItemSelected(item: MenuItem) {
        super.onCompatOptionsItemSelected(item)
        when {
            item.itemId == R.id.menu_source_manage -> startActivity<BookSourceActivity>()

            item.itemId == R.id.menu_group_all -> {
                item.isChecked = true
                searchView.setQuery("", true)
            }

            item.groupId == R.id.menu_group_text -> {
                item.isChecked = true
                searchView.setQuery("$GROUP_QUERY_PREFIX${item.title}", true)
            }
        }
    }

    override fun scrollTo(pos: Int) {
        val layoutManager = binding.rvFind.layoutManager as LinearLayoutManager
        val currentTop = layoutManager.findViewByPosition(pos)?.let { layoutManager.getDecoratedTop(it) }
        val (nextPending, offset) = exploreScrollState(pendingExploreScroll, pos, currentTop)
        pendingExploreScroll = nextPending
        layoutManager.scrollToPositionWithOffset(pos, offset)
    }

    override fun openExplore(sourceUrl: String, title: String, exploreUrl: String?) {
        if (exploreUrl.isNullOrBlank()) return
        startActivity<ExploreShowActivity> {
            putExtra("exploreName", title)
            putExtra("sourceUrl", sourceUrl)
            putExtra("exploreUrl", exploreUrl)
            putExtra("showExploreCategories", true)
        }
    }

    override fun editSource(sourceUrl: String) {
        startActivity<BookSourceEditActivity> {
            putExtra("sourceUrl", sourceUrl)
        }
    }

    override fun toTop(source: BookSourcePart) {
        viewModel.topSource(source)
    }

    override fun deleteSource(source: BookSourcePart) {
        alert(R.string.draw) {
            setMessage(getString(R.string.sure_del) + "\n" + source.bookSourceName)
            noButton()
            yesButton {
                viewModel.deleteSource(source)
            }
        }
    }

    override fun searchBook(bookSource: BookSourcePart) {
        SearchActivity.start(requireContext(), bookSource)
    }

    fun compressExplore() {
        if (!adapter.compressExplore()) {
            if (AppConfig.isEInkMode) {
                binding.rvFind.scrollToPosition(0)
            } else {
                binding.rvFind.smoothScrollToPosition(0)
            }
        }
    }

}
