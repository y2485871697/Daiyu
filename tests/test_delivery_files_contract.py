"""Cross-layer invariants for explicitly delivered chat artifacts."""
import unittest
from pathlib import Path
from xml.etree import ElementTree as ET

MAIN = Path(__file__).resolve().parents[1] / 'app/src/main'
SRC = MAIN / 'kotlin/app/daiyu/android'
CHAT = SRC / 'ui/screens/chat/conversation'
A = '{http://schemas.android.com/apk/res/android}'


class DeliveryFilesContract(unittest.TestCase):
    def test_only_delivery_and_verified_update_caches_can_be_granted(self):
        manifest = ET.parse(MAIN / 'AndroidManifest.xml')
        providers = [p for p in manifest.findall('application/provider')
                     if p.get(A + 'authorities') == '${applicationId}.delivery']
        self.assertEqual(1, len(providers))
        provider = providers[0]
        self.assertEqual('false', provider.get(A + 'exported'))
        self.assertEqual('true', provider.get(A + 'grantUriPermissions'))
        self.assertEqual('@xml/delivery_paths', provider.find('meta-data').get(A + 'resource'))
        paths = ET.parse(MAIN / 'res/xml/delivery_paths.xml').getroot()
        self.assertCountEqual([('cache-path', 'delivered', 'delivery-out/'), ('cache-path', 'updates', 'release-apk/')],
                              [(e.tag, e.get('name'), e.get('path')) for e in paths])
        downloads = (SRC / 'update/ReleaseDownloads.kt').read_text()
        validated = downloads.split('verifyReleaseBytes(file, apk)', 1)[1].split('stage = DownloadStage.READY', 1)[0]
        self.assertIn('ReleaseRepo.APP -> verifyUpgrade(app, file, release.tag)', validated)
        self.assertIn('ReleaseRepo.SCREEN -> verifyScreen(app, file, release.tag)', validated)
        install = downloads.split('fun install(context:', 1)[1].split('\n}', 1)[0]
        self.assertLess(install.index('if (downloaded.stage != DownloadStage.READY || downloaded.release != release) return false'),
                        install.index('FileProvider.getUriForFile(context, "${context.packageName}.delivery", file)'))
        self.assertIn('Intent.FLAG_GRANT_READ_URI_PERMISSION', install)
        self.assertNotIn('FLAG_GRANT_WRITE_URI_PERMISSION', downloads)
        actions = (SRC / 'delivery/DeliveryActions.kt').read_text()
        self.assertIn('File(activity.cacheDir, "delivery-out")', actions)
        self.assertNotIn('release-apk', actions)
        self.assertNotIn('FLAG_GRANT_WRITE_URI_PERMISSION', actions)
        for token in ('FLAG_GRANT_READ_URI_PERMISSION', 'require(mode == "r")', 'Intent.ACTION_VIEW',
                      'Intent.createChooser', 'Intent.EXTRA_EXCLUDE_COMPONENTS', 'Intent.ACTION_INSTALL_PACKAGE',
                      'Intent.ACTION_CREATE_DOCUMENT'):
            self.assertIn(token, actions)
        self.assertIn('android.permission.REQUEST_INSTALL_PACKAGES',
                      [p.get(A + 'name') for p in manifest.findall('uses-permission')])

    def test_only_user_actions_can_grant_a_verified_copy(self):
        tool = (SRC / 'integration/tools/DeliverFilesTool.kt').read_text()
        for token in ('ToolEffect.READ_ONLY', 'admit = admission', 'maximumItems = MAX_FILES', 'requests.distinctBy'):
            self.assertIn(token, tool)
        for token in ('Intent(', 'startActivity', 'FileProvider', 'outputStream('):
            self.assertNotIn(token, tool)
        read = (SRC / 'workspace/PrivateWorkspaceFiles.kt').read_text().split('fun <T> withDeliveryFile', 1)[1].split('fun readPage', 1)[0]
        self.assertIn('pinned(null, cancelled, relative, leafDirectory = false, onFileDenied = onDenied)', read)
        self.assertIn('st_nlink == 1L', read)
        source = (SRC / 'delivery/DeliveryFiles.kt').read_text()
        self.assertIn('MessageDigest.getInstance("SHA-256")', source)
        self.assertIn('inspect(file.request, file.bytes, output, cancelled) == file', source)
        actions = (SRC / 'delivery/DeliveryActions.kt').read_text()
        send = actions.split('private fun send(', 1)[1]
        self.assertLess(send.index('stage(owner, file)'), send.index('FileProvider.getUriForFile'))
        self.assertLess(send.index('stage(request.owner, file)'), send.index('resolver.openOutputStream'))

    def test_only_explicitly_authorized_registration_can_recover_root_owned_leaves(self):
        tool = (SRC / 'integration/tools/DeliverFilesTool.kt').read_text()
        for token in ('if (recovery == null) ToolEffect.READ_ONLY else ToolEffect.WRITE',
                      'PreparedTool.approvedWrite(effect', 'call.authorization.allowedWrites != setOf(effect)',
                      'WriteEffect("workspace.delivery", "recover-file-owner", workingDirectory.path, paths)'):
            self.assertIn(token, tool)
        commands = (SRC / 'integration/tools/RunCommandTools.kt').read_text()
        self.assertIn('privateWorkspace && configuration.backend == "android" && configuration.root', commands)
        self.assertIn('PrivateWorkspaceRecovery.delivery(context, configuration.rootExecutable)', commands)
        files = (SRC / 'workspace/PrivateWorkspaceFiles.kt').read_text()
        for token in ('paths.rootParts.firstOrNull() == "workspace"', 'recover.prepare(name, false, identity(stat)',
                      'isDirectory || onFileDenied == null || failure.errno != OsConstants.EACCES',
                      'before.st_nlink != 1L || before.st_uid != 0', 'id == deniedIdentity'):
            self.assertIn(token, files)
        for name in ('DeliveryActions.kt', 'RestoredDeliveryFiles.kt'):
            self.assertNotIn('PrivateWorkspaceRecovery', (SRC / 'delivery' / name).read_text())

    def test_turn_and_archive_use_only_confirmed_tool_results(self):
        mapper = (CHAT / 'ChatTurnMapper.kt').read_text()
        receipt = mapper.split('deliveryReceipt =', 1)[1].split('awaitingDispatch =', 1)[0]
        self.assertIn('DELIVERY_TOOL', receipt)
        self.assertIn('WorkStepState.OK', receipt)
        self.assertIn('block.result', receipt)
        self.assertNotIn('block.invocation.arguments', receipt)
        card = (CHAT / 'DeliveryCard.kt').read_text()
        model = (CHAT / 'ChatScreenModels.kt').read_text()
        for token in ('toolName == app.daiyu.android.delivery.DELIVERY_TOOL', 'state == WorkStepState.OK',
                      'state == WorkStepState.UNKNOWN', 'DeliveryFiles.decode(deliveryReceipt)'):
            self.assertIn(token, model)
        for token in ('step.owner?.conversationId != owner', 'step.deliveredFiles', 'DeliveryAction.INSTALL'):
            self.assertIn(token, card)
        history = (CHAT / 'IndexedHistoryRow.kt').read_text()
        self.assertIn('val snapshot = ReplySnapshotKey(turn)', history)
        self.assertIn('if (hasDeliveries(turn)) IndexedTurnExtras(turnExtras, snapshot)', history)
        self.assertIn('rememberUpdatedState(turnExtras)', history)
        self.assertIn('extras.value(snapshot)', history.split('private fun IndexedTurnExtras(', 1)[1])
        activity = (SRC / 'MainActivity.kt').read_text()
        # A retained page must bind the card to its own captured owner,
        # not to whichever conversation is foreground at click time.
        binding = activity.split('val switchDrawOwner = pageState.conversationKey\n', 1)[1]
        page, rest = binding.split('}, deliveryCard = { turnKey, step ->', 1)
        self.assertIn('owner = pageState.conversationKey, modifier = Modifier.fillMaxSize()', page)
        self.assertIn('ChatPageSnapshotKey(pageState)', page)
        card_binding = rest.split('}, hasTurnExtras =', 1)[0]
        self.assertNotIn('val switchDrawOwner', page + card_binding)
        self.assertIn('DeliveryCard(turnKey, step, switchDrawOwner, deliveryActions,', card_binding)
        self.assertIn('val prepareDelivery = routeActive && pageCurrent', card_binding)
        self.assertIn('active = prepareDelivery && presented && !sidebarVisible', card_binding)

    def test_file_actions_use_attachment_style_without_dismiss_buttons(self):
        card = (CHAT / 'DeliveryCard.kt').read_text()
        self.assertNotIn('DaiyuChoiceSheet', card)
        self.assertIn('DeliveryFileMenu(file.name, options, onDismiss = { menu = null })', card)
        menu = card.split('private fun DeliveryFileMenu(', 1)[1]
        self.assertIn('ChatSelectionSheet(title, onDismiss, showCloseButton = false, titleFontSize = 20.sp)', menu)
        self.assertNotIn('footer', menu)
        self.assertNotIn('取消', menu)
        for token in ('Icon(option.icon', 'DaiyuIcons.ChevronRight', 'verticalScroll', 'finishSelection', 'option.onSelect()'):
            self.assertIn(token, menu)

    def test_card_moves_count_to_footer_and_keeps_independent_file_menu(self):
        card = (CHAT / 'DeliveryCard.kt').read_text()
        header = card.split('DeliveryCardSurface(turnKey, colors, entrance) {', 1)[1].split('shown.forEach', 1)[0]
        self.assertNotIn('交付了', header)
        footer = card.split('if (files.size > 4) ConversationTextButton', 1)[1].split('if (canInteract) menu?.let', 1)[0]
        self.assertIn('single -> deliveryFormat(files.first().extension).label', footer)
        self.assertIn('${files.size} 个文件 · ${rememberDeliverySize', footer)
        self.assertNotIn('Icon(', header)
        trigger = card.split('ConversationIconButton(onClick = { menu = file }', 1)[1].split('}', 1)[0]
        self.assertIn('minWidth = 44.dp, minHeight = 44.dp', trigger)
        self.assertIn('Icon(DaiyuIcons.ChevronDown, "展开 ${file.name} 的操作菜单"', card)

    def test_file_check_starts_on_requested_chat_before_handoff_without_owning_input(self):
        host = (SRC / 'MainActivity.kt').read_text()
        page = host.split('ChatPageContent { presented, onReady ->', 1)[1].split('hasTurnExtras', 1)[0]
        self.assertIn('val switchDrawOwner = pageState.conversationKey', host)
        self.assertIn('frameChatOwner by derivedStateOf(structuralEqualityPolicy()) { chatState.conversationKey }', host)
        self.assertIn('val pageCurrent = switchDrawOwner == frameChatOwner && pageGeneration == editorGeneration', page)
        call = page.split('val prepareDelivery =', 1)[1]
        self.assertEqual('routeActive && pageCurrent', call.splitlines()[0].strip())
        self.assertIn('loadFilePresentation = prepareDelivery,', call)
        self.assertIn('active = prepareDelivery && presented && !sidebarVisible', call)
        card = (CHAT / 'DeliveryCard.kt').read_text()
        check = card.split('LaunchedEffect(loadFilePresentation, revision) {', 1)[1].split('val prepared = presentation', 1)[0]
        self.assertIn('if (!loadFilePresentation) return@LaunchedEffect', check)
        self.assertIn('val checked = try', check)
        self.assertIn('source.checkSize(it)', check)
        self.assertNotIn('if (!active)', check)
        self.assertIn('key(owner, turnKey, step.renderKey, files)', card)

    def test_apk_metadata_and_image_thumbnails_do_not_require_interaction(self):
        card = (CHAT / 'DeliveryCard.kt').read_text()
        loading = card.split('private suspend fun DeliveryActions.cardThumbnails', 1)[1].split('@Composable', 1)[0]
        for token in ('file.bytes > 96L * 1024 * 1024', 'preview(context, owner, file, true)', 'return samples'):
            self.assertIn(token, loading)
        self.assertIn('ready.filter { it !in initialFiles }', card)
        self.assertIn('val copy = stage(owner, file)', card)
        self.assertIn('app.loadLabel(pm)', card)
        self.assertIn('app.loadIcon(pm)', card)
        self.assertIn('val info = sample?.appInfo ?: file.request.description.takeIf { prepared != null }', card)
        self.assertIn('Image(sample.image.asImageBitmap()', card)

    def test_markdown_preview_does_not_use_chat_viewport_coordinates(self):
        card = (CHAT / 'DeliveryCard.kt').read_text()
        preview = card.split('internal fun FilePreview(', 1)[1].split('\n}', 1)[0]
        # Reopening a dialog can hit a cached size from a different layout root.
        self.assertRegex(preview, r'CompositionLocalProvider\(LocalReplySegments provides null\)\s*\{\s*'
                                  r'MessageMarkdown\(text,')

    def test_delivery_and_workspace_share_fullscreen_media_not_document_sheet(self):
        card = (CHAT / 'DeliveryCard.kt').read_text()
        route = card.split('internal fun FilePreview(', 1)[1].split('private fun DeliveryCardSurface', 1)[0]
        self.assertIn('fileMediaSelection(file, ready) { actions.stage(owner, it) }', card)
        self.assertIn('fileMediaSelection(file, listOf(file)) { stage() }', route)
        self.assertLess(route.index('ChatMediaPreviewDialog(selection,'), route.index('AssistantPreviewDialog('))
        self.assertIn('if (file.isAudio)', route)
        self.assertIn('FileAudioPreview(stage = stage)', route)
        self.assertNotIn('sample?.image', route)
        self.assertNotIn('FilePlaybackPreview', route)
        self.assertIn('FileMenuAction.PREVIEW -> FilePreview(action, stage = { stage() }',
                      (SRC / 'ui/screens/settings/PrivateWorkspacePanel.kt').read_text())

    def test_card_only_formats_sizes_when_bytes_or_locale_change(self):
        card = (CHAT / 'DeliveryCard.kt').read_text()
        self.assertEqual(1, card.count('Formatter.formatShortFileSize('))
        self.assertIn('val locales = LocalConfiguration.current.locales', card)
        self.assertIn('remember(context, locales, bytes) { Formatter.formatShortFileSize(context, bytes) }', card)
        self.assertEqual(2, card.count('rememberDeliverySize(context, file.bytes)'))
        self.assertIn('rememberDeliverySize(context, files.sumOf { it.bytes })', card)

    def test_apk_size_has_a_stable_leading_slot_before_async_metadata(self):
        card = (CHAT / 'DeliveryCard.kt').read_text()
        row = card.split('shown.forEachIndexed', 1)[1].split('ConversationIconButton', 1)[0]
        apk = row.split('} else if (ext == "apk") {', 1)[1].split('} else {', 1)[0]
        self.assertIn('file.request.description.takeIf { prepared != null }', apk)
        self.assertLess(apk.index('Text(rememberDeliverySize(context, file.bytes)'),
                        apk.index('if (!info.isNullOrBlank())'))
        self.assertIn('Text(" · $info", Modifier.weight(1f, fill = false)', apk)
        self.assertEqual(1, apk.count('rememberDeliverySize'))
        self.assertNotIn('Text(description,', apk)

    def test_apk_display_cache_cannot_mark_a_file_available(self):
        card = (CHAT / 'DeliveryCard.kt').read_text()
        self.assertIn('LruCache<ApkDisplayKey, Sample>(16)', card)
        self.assertIn('ApkDisplayKey(owner, file.fingerprint, context.resources.configuration.locales', card)
        self.assertLess(card.index('val result = preview(context, owner, file, true)'), card.index('apkDisplays.put('))
        self.assertIn('file.extension == "apk" && result.appInfo != null', card)
        self.assertEqual(1, card.count('apkDisplays.get('))
        sample = card.split('val sample = when {', 1)[1].split('val format = remember', 1)[0]
        self.assertLess(sample.index('missing -> null'), sample.index('prepared == null && ext == "apk"'))
        self.assertIn('apkDisplays.get(apkDisplayKey(context, owner, file))', sample)
        self.assertIn('val canInteract = active && prepared != null', card)
        self.assertIn('val ready = prepared?.available.orEmpty()', card)

    def test_sidebar_prevents_save_without_muting_the_icon_or_label(self):
        card = (CHAT / 'DeliveryCard.kt').read_text()
        footer = card.split('if (files.size > 4) ConversationTextButton', 1)[1].split('if (canInteract) menu?.let', 1)[0]
        self.assertIn('active = prepareDelivery && presented && !sidebarVisible', (SRC / 'MainActivity.kt').read_text())
        self.assertIn('val enabled = canInteract && ready.isNotEmpty()', footer)
        self.assertIn('conversationClickable(enabled = enabled)', footer)
        self.assertIn('val saveColor = if (displayCount == 0) colors.muted.copy(alpha = .6f) else colors.accent', footer)
        self.assertIn('tint = saveColor', footer)
        self.assertIn('color = saveColor', footer)

    def test_history_remount_reuses_only_the_footer_count_until_fresh_check(self):
        card = (CHAT / 'DeliveryCard.kt').read_text()
        self.assertIn('LruCache<DeliveryFooterKey, Int>(64)', card)
        self.assertIn('DeliveryFooterKey(owner, turnKey, files.map { it.fingerprint })', card)
        self.assertIn('val priorCount = remember(footerKey) { deliveryFooterCounts.get(footerKey) }', card)
        self.assertLess(card.index('source.checkSize(it)'), card.index('deliveryFooterCounts.put(footerKey, checked.size)'))
        self.assertIn('val displayCount = prepared?.available?.size ?: priorCount ?: files.size', card)
        self.assertIn('displayCount in 1 until files.size -> "保存可用文件"', card)
        self.assertIn('val ready = prepared?.available.orEmpty()', card)
        self.assertIn('val canInteract = active && prepared != null', card)
        self.assertIn('val enabled = canInteract && ready.isNotEmpty()', card)
        self.assertNotIn('displayCount', card.split('if (canInteract) menu?.let', 1)[1])

    def test_checked_card_footer_has_save_button_even_when_files_are_unavailable(self):
        card = (CHAT / 'DeliveryCard.kt').read_text()
        footer = card.split('if (files.size > 4) ConversationTextButton', 1)[1].split('if (canInteract) menu?.let', 1)[0]
        self.assertIn('val enabled = canInteract && ready.isNotEmpty()', footer)
        self.assertIn('Icon(DaiyuIcons.Import', footer)
        self.assertIn('heightIn(min = 44.dp)', footer)
        self.assertIn('files.size == 1 -> "保存到手机"', footer)
        self.assertIn('conversationClickable(enabled = enabled) { actions.run(owner, ready, DeliveryAction.SAVE) }', footer)
        self.assertIn('"保存可用文件"', footer)
        self.assertIn('"全部保存"', footer)

    def test_compact_clear_material_follows_global_blur_setting_without_relayout(self):
        card = (CHAT / 'DeliveryCard.kt').read_text()
        theme = (SRC / 'ui/app/AgentAppTheme.kt').read_text()
        self.assertIn('LocalBlurEnabled provides appearance.blurEnabled', theme)
        material = card.split('private fun DeliveryCardSurface(', 1)[1].split('// Display only:', 1)[0]
        self.assertIn('val clearGlass = LocalBlurEnabled.current && Build.VERSION.SDK_INT >= 33 && isRuntimeShaderSupported()', material)
        self.assertIn('Modifier.streamingWorkflowSurface(colors.surface, colors.line, 19.dp).background(oldWash)', material)
        self.assertIn('Brush.linearGradient(listOf(Color.Transparent, colors.accent.copy(alpha = if (colors.dark) .08f else .045f)))', material)
        self.assertIn('Box(Modifier.matchParentSize().blur(9.dp).background(tint))', material)
        self.assertEqual(1, material.count('.blur('))
        self.assertEqual(1, material.count('Column(Modifier.fillMaxWidth(), content = content)'))
        self.assertNotIn('captureForTopBar', material)
        self.assertIn('val tileSize = 38.dp', card)

    def test_delivery_types_are_visual_only_and_keep_size_separate(self):
        card = (CHAT / 'DeliveryCard.kt').read_text()
        row = card.split('shown.forEachIndexed', 1)[1].split('if (files.size > 4)', 1)[0]
        self.assertIn('TextOverflow.MiddleEllipsis', row)
        self.assertIn('Text(description, Modifier.weight(1f, fill = false)', row)
        self.assertIn('Text(" · ${rememberDeliverySize(context, file.bytes)}"', row)
        mapping = card.split('private fun deliveryFormat(', 1)[1].split('@Composable', 1)[0]
        for ext, kind in [('apk', 'APP'), ('pdf', 'PDF'), ('docx', 'DOCUMENT'), ('xlsx', 'SHEET'),
                          ('pptx', 'SLIDES'), ('png', 'PICTURE'), ('mp4', 'VIDEO'), ('mp3', 'AUDIO'),
                          ('7z', 'ARCHIVE'), ('html', 'WEB'), ('kt', 'CODE'), ('json', 'CONFIG'), ('md', 'TEXT')]:
            self.assertRegex(mapping, rf'"{ext}"[^\n]* -> DeliveryFormat\.{kind}\b')
        self.assertIn('else -> DeliveryFormat.OTHER', mapping)
        self.assertNotIn('deliveryFormat(', card.split('fun open(file: DeliveryFile)', 1)[1].split('val single =', 1)[0])

    def test_locate_rebases_verified_receipt_and_targets_the_file_in_the_browser(self):
        actions = (SRC / 'delivery/DeliveryActions.kt').read_text()
        self.assertIn('DeliveryAction.LOCATE -> locate(owner, file)', actions)
        locate = actions.split('private fun locate(', 1)[1].split('suspend fun <T> read', 1)[0]
        self.assertIn('freezeConversationWorkspaceOnWorker(ConversationId(owner))', locate)
        self.assertIn('if (canNavigate()) openLocation(location)', locate)
        files = (SRC / 'delivery/DeliveryFiles.kt').read_text().split('fun locate(', 1)[1].split('fun stage(', 1)[0]
        for token in ('paths.rootParts.take(prefix.size) == prefix',
                      'inspect(file.request, file.bytes, null, cancelled) == file',
                      'paths.rootParts.drop(prefix.size) + file.request.path'):
            self.assertIn(token, files)
        settings = SRC / 'ui/screens/settings'
        for panel in ('PrivateWorkspacePanel.kt', 'LinuxRootfsPanel.kt'):
            source = (settings / panel).read_text()
            self.assertIn('files.listAll(files.directoryAt(target.substringBeforeLast', source)
            self.assertIn('result.entries.indexOfFirst { it.isLocatedFile(target) }', source)
            self.assertIn('LinuxFileEntryCard(located = entry.isLocatedFile(initialFile))', source)
        workspace = (settings / 'WorkspaceSettingsScreen.kt').read_text()
        self.assertIn('rootfs.generation == expectedRootfs.generation', workspace)
        self.assertIn('listState.requestScrollToItem', workspace)

    def test_receipt_closes_its_own_section_before_the_next_step_or_reply(self):
        row = (CHAT / 'ChatMessageList.kt').read_text()
        self.assertNotIn('DeliveryPhase', row)
        slot = 'LocalDeliveryCard.current(turn.listKey, step)'
        self.assertEqual(1, row.count(slot))
        self.assertLess(row.index('AssistantWorkflow(it, ordered.steps'), row.index(slot))
        self.assertLess(row.index(slot), row.index('if (ordered.body.isNotEmpty() && bodyVisible)'))
        partition = (CHAT / 'AssistantWorkflowContent.kt').read_text()
        self.assertIn('if (steps.lastDelivery() != null || body.any', partition)
        self.assertIn('val tail = last && steps.lastDelivery() == null', partition)
        self.assertIn('running = tail && running', partition)
        self.assertIn('?.takeIf { it.deliveredFiles.isNotEmpty() }', partition)

    def test_html_opens_verified_offline_browser_not_source_or_task_tab(self):
        card = (CHAT / 'DeliveryCard.kt').read_text()
        click = card.split('fun open(file: DeliveryFile)', 1)[1].split('Column(', 1)[0]
        self.assertLess(click.index('file.html ->'), click.index('file.previewable ->'))
        self.assertIn('DeliveryAction.BROWSE_HTML', click)
        actions = (SRC / 'delivery/DeliveryActions.kt').read_text()
        self.assertIn('if (canNavigate()) {\n                    openHtml(document)', actions)
        read = (SRC / 'delivery/DeliveryFiles.kt').read_text().split('fun readHtml(', 1)[1].split('fun stage(', 1)[0]
        self.assertIn('if (record != null) restored.stage(record, file, output, cancelled)', actions)
        for token in ('file.html && file.bytes <= MAX_BROWSER_HTML_BYTES', 'stage(file, output, cancelled)'):
            self.assertIn(token, read)
        browser = (SRC / 'ui/screens/browser/DeliveryHtmlBrowser.kt').read_text()
        for token in ('StandardChatSheet', 'loadDataWithBaseURL(null, OFFLINE_HTML_PREFIX', 'blockNetworkLoads = true',
                      'allowContentAccess = false', 'allowFileAccess = false', 'shouldOverrideUrlLoading', 'it.destroy()'):
            self.assertIn(token, browser)
        self.assertNotIn('BrowserUiPool', browser)
        self.assertNotIn('addJavascriptInterface', browser)

    def test_apk_tap_installs_while_long_press_and_chevron_open_the_same_menu(self):
        card = (CHAT / 'DeliveryCard.kt').read_text()
        dispatch = card.split('fun open(file: DeliveryFile)', 1)[1].split('Column(', 1)[0]
        self.assertLess(dispatch.index('file.extension == "apk" -> actions.run(owner, listOf(file), DeliveryAction.INSTALL)'),
                        dispatch.index('file.previewable -> preview = file'))
        row = card.split('shown.forEach', 1)[1].split('if (files.size > 4)', 1)[0]
        self.assertIn('Row(Modifier.weight(1f).combinedClickable(', row)
        self.assertIn('onClick = { if (missing) menu = file else open(file) }', row)
        self.assertRegex(row, r'\n( +)}\n\1ConversationIconButton\(onClick = \{ menu = file }, enabled = canInteract')
        self.assertIn('DaiyuIcons.ChevronDown', row)
        self.assertIn('onLongClick = { menu = file }', row)
        menu = card.split('if (canInteract) menu?.let', 1)[1].split('if (canInteract) preview?', 1)[0]
        self.assertIn('fileMenuOptions(file, available = file in ready', menu)
        for action in ('SAVE', 'LOCATE', 'SHARE', 'OPEN', 'COPY'):
            self.assertIn('run(DeliveryAction.' + action + ')', menu)
        shared = card.split('internal fun fileMenuOptions(', 1)[1].split('@Composable', 1)[0]
        for label in ('分享文件', '在工作区中定位', '保存到手机', '复制工作区相对路径'):
            self.assertIn(label, shared)
        self.assertIn('if (file.extension != "apk")', shared)
        self.assertIn('if (onSave != null)', shared)
        self.assertIn('if (onLocate != null)', shared)
        self.assertNotIn('preview = file', row)
        self.assertNotIn('Text("安装"', row)
        self.assertNotIn('请确认来源可信', card)
        previewable = card.split('private val NamedFile.previewable:', 1)[1].splitlines()[0]
        self.assertNotIn('"apk"', previewable)
        actions = (SRC / 'delivery/DeliveryActions.kt').read_text()
        self.assertIn('DeliveryAction.INSTALL -> grant(Intent(Intent.ACTION_INSTALL_PACKAGE, uri))', actions)
        self.assertNotIn('canRequestPackageInstalls()', actions)
        self.assertNotIn('ACTION_MANAGE_UNKNOWN_APP_SOURCES', actions)

    def test_html_preview_diagnostics_distinguish_mount_load_and_renderer_without_recording_document(self):
        browser = (SRC / 'ui/screens/browser/DeliveryHtmlBrowser.kt').read_text()
        for phase in ('host_lifecycle', 'layout', 'created', 'load_requested', 'page_started',
                      'page_commit_visible', 'page_finished', 'visual_state_ready', 'main_frame_error',
                      'renderer_crashed', 'released'):
            self.assertIn(f'"{phase}"', browser)
        trace = browser.split('private fun htmlPreviewTrace', 1)[1].split('@SuppressLint', 1)[0]
        self.assertIn('if (!ChatGeometryTrace.active) return', trace)
        self.assertIn('request.isForMainFrame', browser)
        self.assertIn('error.errorCode', browser)
        finished = browser.split('override fun onPageFinished', 1)[1].split('override fun onReceivedError', 1)[0]
        self.assertIn('if (ChatGeometryTrace.active && !visualStateRequested)', finished)
        self.assertLess(finished.index('visualStateRequested = true'), finished.index('view.postVisualStateCallback'))
        self.assertIn('htmlPreviewTrace(requestId, "visual_state_ready", view)', finished)
        for sensitive in ('document', 'url', 'description', 'markup', 'exception'):
            self.assertNotIn(sensitive, trace.lower())

    def test_html_sheet_corrects_only_the_visible_rebound_without_changing_the_web_viewport(self):
        browser = (SRC / 'ui/screens/browser/DeliveryHtmlBrowser.kt').read_text()
        panel = browser.split('testTag("delivery-html-browser").onGloballyPositioned', 1)[1].split('Row(Modifier.fillMaxWidth()', 1)[0]
        self.assertIn('panel.findRootCoordinates().size.height', panel)
        self.assertIn('panel.localToRoot(Offset(0f, panel.size.height.toFloat())).y', panel)
        self.assertIn('rootHeight - safeDrawing.getBottom(density) - bottom', panel)
        self.assertIn('!motion.moving && gap >= .5f && gap <= rootHeight * .005f) gap else 0f', panel)
        self.assertIn('bottomGap.floatValue = correction', panel)
        layer = browser.split('testTag("delivery-html-webview")', 1)[1].split('factory =', 1)[0]
        self.assertIn('graphicsLayer {', layer)
        self.assertIn('transformOrigin = TransformOrigin(.5f, 0f)', layer)
        self.assertIn('1f + bottomGap.floatValue / size.height else 1f', layer)
        self.assertNotIn('scaleX =', layer)
        factory = browser.split('factory = { context ->', 1)[1].split('loadDataWithBaseURL(', 1)[0]
        self.assertIn('LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)', factory)
        for axis in ('Vertical', 'Horizontal'):
            self.assertIn(f'is{axis}ScrollBarEnabled = false', factory)
        for interference in ('setOnTouchListener', 'evaluateJavascript', 'setInitialScale', 'overflow:hidden'):
            self.assertNotIn(interference, browser)

    def test_cancelled_back_probe_observes_both_layers_without_consuming_the_gesture(self):
        browser = (SRC / 'ui/screens/browser/DeliveryHtmlBrowser.kt').read_text()
        probe = browser.split('private class PreviewEdgeProbe', 1)[1].split('@SuppressLint', 1)[0]
        for token in ('panel?.takeIf { it.isAttached }', 'page?.takeIf { it.isAttached }',
                      'inner.findRootCoordinates() !== root', 'outer.localToRoot', 'inner.localToRoot',
                      'if (values == last) return', '"edge_draw"', '"panel_b_x10"', '"panel_l_x10"',
                      '"panel_r_x10"', '"gap_l_x10"', '"gap_r_x10"', '"gap_b_x10"', '"correction_x10"'):
            self.assertIn(token, probe)
        for forbidden in ('document', 'markup', 'url', 'file.name', 'Bitmap', 'requestLayout', 'invalidate('):
            self.assertNotIn(forbidden, probe)
        self.assertIn('val edgeProbe = remember(attempt) {', browser)
        self.assertIn('PreviewEdgeProbe()', browser.split('val edgeProbe = remember(attempt) {', 1)[1].split('}', 1)[0])
        self.assertIn('if (ChatGeometryTrace.active) edgeProbe.sample(', browser)
        self.assertIn('tree.addOnDrawListener(listener)', browser)
        self.assertIn('tree.removeOnDrawListener(listener)', browser)
        self.assertIn('edgeProbe.panel = panel', browser)
        self.assertIn('onGloballyPositioned { edgeProbe.page = it }', browser)
        self.assertNotIn('BackHandler(', browser)

    def test_html_predictive_back_uses_one_bottom_anchor_and_exact_reset(self):
        motion = (SRC / 'ui/screens/browser/DeliverySheetMotion.kt').read_text()
        browser = (SRC / 'ui/screens/browser/DeliveryHtmlBrowser.kt').read_text()
        sheet = (SRC / 'browser/ported/ui/chat/StandardChatSheet.kt').read_text()
        tabs = (SRC / 'browser/ported/ui/browser/BrowserSheet.kt').read_text()
        self.assertIn('sheetModifier = motion::modifier, bindBack = { dismiss -> motion.Bind(attempt, dismiss) }', browser)
        self.assertNotIn('bindBack =', tabs)
        for token in ('sheetModifier: ((() -> Float) -> Modifier)? = null', 'sheetState.hasExpandedState) sheetState.requireOffset() else 0f', 'if (bindBack != null)',
                      'sheetState.hide()', 'if (!sheetState.isVisible) onDismiss()'):
            self.assertIn(token, sheet)
        for token in ('as? ComponentDialog', 'dialog.onBackPressedDispatcher.addCallback(dialog, callback)',
                      'TransformOrigin(.5f, 1f)', 'translationY = if (factor == 1f) 0f else sheetOffset() * (1f - factor)', 'scaleX = factor', 'scaleY = factor', 'callback.remove()',
                      'if (event == Lifecycle.Event.ON_STOP) reset()'):
            self.assertIn(token, motion)
        cancel = motion.split('override fun handleOnBackCancelled()', 1)[1].split('override fun handleOnBackPressed()', 1)[0]
        self.assertLess(cancel.index('animate(progress, 0f'), cancel.index('progress = 0f'))
        self.assertNotIn('close()', cancel)
        self.assertIn('if (!motion.moving && size.height > 0f)', browser)
        self.assertIn('"composition_entered"', browser)
        self.assertIn('"sheet_entered"', browser)

    def test_html_open_timing_links_verified_read_factory_and_load_without_logging_payload(self):
        actions = (SRC / 'delivery/DeliveryActions.kt').read_text().split('private fun browseHtml(', 1)[1].split('private fun locate(', 1)[0]
        order = ['trace("open_requested")', 'read(owner)', 'it.readHtml(file, attempt)', 'trace("read_verified")',
                 'if (canNavigate()) {', 'openHtml(document)', 'trace("route_applied")']
        self.assertEqual(sorted(map(actions.index, order)), list(map(actions.index, order)))
        self.assertIn('if (ChatGeometryTrace.active) ChatGeometryTrace.newId() else null', actions)
        self.assertIn('"delivery_html_preview", "attempt" to attempt, "phase" to phase)', actions)
        files = (SRC / 'delivery/DeliveryFiles.kt').read_text()
        self.assertIn('val openAttempt: Long? = null', files)
        self.assertIn('), openAttempt)', files.split('return DeliveryHtmlDocument(', 1)[1].split('}', 1)[0])
        browser = (SRC / 'ui/screens/browser/DeliveryHtmlBrowser.kt').read_text()
        self.assertIn('if (revision == 0) document.openAttempt ?: ChatGeometryTrace.newId() else ChatGeometryTrace.newId()', browser)
        factory = browser.split('private fun createPreviewView(', 1)[1].split('@SuppressLint', 1)[0]
        order = ['if (!ChatGeometryTrace.active) return WebView(context)', '"factory_entered"',
                 'val start = System.nanoTime()', 'val view = WebView(context)', 'System.nanoTime() - start',
                 '"webview_constructed"', '"constructor_ns" to elapsed', 'return view']
        self.assertEqual(sorted(map(factory.index, order)), list(map(factory.index, order)))
        load = browser.split('factory = { context -> createPreviewView(context, attempt).apply {', 1)[1]
        self.assertLess(load.index('"load_requested"'), load.index('loadDataWithBaseURL('))
        self.assertLess(load.index('loadDataWithBaseURL('), load.index('"load_returned"'))
        traces = actions.split('fun trace(phase: String)', 1)[1].split('}', 1)[0] + factory
        for sensitive in ('document', 'file.', 'owner', 'markup', 'description', 'url', 'exception'):
            self.assertNotIn(sensitive, traces.lower())

    def test_preview_waits_for_async_engine_without_reusing_webviews_or_opening_hidden_content(self):
        folder = SRC / 'ui/screens/browser'
        startup = (folder / 'DeliveryWebViewStartup.kt').read_text()
        browser = (folder / 'DeliveryHtmlBrowser.kt').read_text()
        for token in ('WebViewCompat.startUpWebView(app,', 'Dispatchers.IO.asExecutor()',
                      'context.applicationContext', 'withTimeoutOrNull(', 'pending === request',
                      'override fun onError(', 'request.complete(false)', 'request.complete(true)'):
            self.assertIn(token, startup)
        for token in ('WebView(context)', 'loadDataWithBaseURL(', 'document.', 'activity.', 'BrowserUiPool'):
            self.assertNotIn(token, startup)
        order = ['if (lifecycleState.isAtLeast(Lifecycle.State.RESUMED)) key(revision)',
                 'DeliveryWebViewStartup.ready', 'if (!ready && !failed)', 'LaunchedEffect(attempt)',
                 'DeliveryWebViewStartup.awaitReady(app)', '"engine_ready"', '"engine_start_failed"',
                 'if (failed || !ready || !sheetInView)', 'else AndroidView(', 'createPreviewView(context, attempt).apply',
                 'blockNetworkLoads = true', 'loadDataWithBaseURL(', 'it.destroy()']
        positions = [browser.index(token) for token in order]
        self.assertEqual(positions, sorted(positions))

    def test_html_first_web_frame_waits_for_drawn_panel_not_a_timer_or_diagnostic_flag(self):
        browser = (SRC / 'ui/screens/browser/DeliveryHtmlBrowser.kt').read_text()
        gate = browser.split('var sheetInView by remember(host) { mutableStateOf(false) }', 1)[1]
        listener = gate.split('val listener = ViewTreeObserver.OnDrawListener {', 1)[1].split('tree.addOnDrawListener', 1)[0]
        condition = listener.split('if (!sheetInView)', 1)[1].split('sheetInView = true', 1)[0]
        for token in ('panel.isAttached', 'panel.size.height > 0', 'panel.findRootCoordinates().size.height',
                      'panel.localToRoot(Offset(0f, panel.size.height.toFloat())).y', 'bottom <= rootHeight + 1f'):
            self.assertIn(token, condition)
        self.assertNotIn('ChatGeometryTrace', condition)
        self.assertNotIn('sheetInView = false', gate)
        self.assertNotIn('delay(', gate)
        self.assertIn('"sheet_in_view"', listener)
        self.assertLess(gate.index('DeliveryWebViewStartup.awaitReady(app)'), gate.index('if (failed || !ready || !sheetInView)'))
        self.assertLess(gate.index('if (failed || !ready || !sheetInView)'), gate.index('else AndroidView('))

    def test_html_open_pairs_existing_samples_with_overlapping_main_and_sheet_frames(self):
        browser = (SRC / 'ui/screens/browser/DeliveryHtmlBrowser.kt').read_text()
        window = (SRC / 'diagnostics/WindowFramePerformance.kt').read_text()
        probe = (SRC / 'diagnostics/HtmlOpenEvidence.kt').read_text()
        log = (SRC / 'diagnostics/FramePerformanceLog.kt').read_text()
        for phase in ('host_effect', 'sheet_effect', 'sheet_draw_started'):
            self.assertIn(f'htmlPreviewTrace(attempt, "{phase}")', browser)
        self.assertIn('as? ComponentDialog)?.window', browser)
        self.assertIn('metrics?.registerWindow(window, "html-sheet")', browser)
        self.assertIn('metrics?.unregisterWindow(window)', browser)
        self.assertIn('htmlOpen.mark(epoch, row)', window)
        self.assertEqual(window.count('htmlOpen.append(log, epoch, row)'), 2)
        for token in ('phase != "route_applied"', 'phase != "composition_entered"', 'phase == "released"',
                      'minOf(it.end, at)', 'at + 1_000_000_000L', 'recent.takeLast(3)', 'visit.epoch != epoch',
                      'window != "main" && window != "html-sheet"', 'start + duration > visit.start',
                      '"main_slow_stack"', '"main_slow_message"', '"areas", JSONArray(areas.toList())'):
            self.assertIn(token, probe)
        for unsafe in ('put("dispatch"', 'put("symbols"', 'put("page"', 'thread.stackTrace', 'postDelayed('):
            self.assertNotIn(unsafe, probe)
        self.assertIn('writeRow(bytes, "delivery-html-work", deliveryHtmlFileBytes)', log)
        self.assertIn('"delivery-html-work"', log.split('fun clear() = synchronized(fileLock)', 1)[1].split('fun export()', 1)[0])
        self.assertIn('.put("delivery_html_work", exportRows("delivery-html-work", deliveryHtmlFileBytes))', log)

    def test_html_preview_diagnostics_survive_general_frame_log_rotation(self):
        log = (SRC / 'diagnostics/FramePerformanceLog.kt').read_text()
        self.assertIn('deliveryHtmlFileBytes = minOf(maxFileBytes, 32L * 1024)', log)
        self.assertIn('row.optString("event") == "delivery_html_preview"', log)
        self.assertIn('HTML_EDGE_PHASES = setOf("edge_draw", "sheet_edge")', log)
        self.assertIn('if (edge) writeRow(bytes, "delivery-html-edge", deliveryHtmlFileBytes)', log)
        self.assertIn('else writeRow(bytes, "delivery-html-preview", deliveryHtmlFileBytes)', log)
        self.assertIn('.put("delivery_html_edge", exportRows("delivery-html-edge", deliveryHtmlFileBytes))', log)
        clear = log.split('fun clear()', 1)[1].split('fun export()', 1)[0]
        self.assertIn('"delivery-html-preview"', clear)
        self.assertIn('"delivery-html-edge"', clear)
        self.assertIn('.put("delivery_html_preview", exportRows("delivery-html-preview", deliveryHtmlFileBytes))', log)

    def test_completed_history_measures_receipt_before_async_check_without_granting_actions(self):
        card = (CHAT / 'DeliveryCard.kt').read_text()
        self.assertNotIn('LocalDeliveryPhase', card)
        self.assertNotIn('RunStatus.COMPLETED', card)
        self.assertIn('if (files.isEmpty()) return', card)
        self.assertNotIn('presentation ?: return', card)
        self.assertIn('val ready = prepared?.available.orEmpty()', card)
        self.assertIn('val missing = prepared != null && file !in ready', card)
        self.assertIn('displayCount != files.size -> "$displayCount 个可用"', card)
        self.assertIn('context, files.sumOf { it.bytes }', card)
        self.assertIn('prepared?.thumbnails?.get(file)', card)
        self.assertNotIn('maxLines = 2', card.split('shown.forEachIndexed', 1)[1].split('ConversationIconButton', 1)[0])

    def test_live_card_layout_does_not_wait_for_background_preparation(self):
        card = (CHAT / 'DeliveryCard.kt').read_text().split('internal fun DeliveryCard(', 1)[1]
        self.assertNotIn('return@key', card.split('internal data class DeliveryMenuOption', 1)[0])
        self.assertIn('key(owner, turnKey, step.renderKey, files) {\n        DeliveryCardContent(', card)
        preparation, content = card.split('val prepared = presentation', 1)
        self.assertIn('LaunchedEffect(loadFilePresentation, revision)', preparation)
        self.assertIn('presentation = DeliveryCardPresentation(checked, initialThumbnails)', preparation)
        for node in ('Column(', 'Box(', 'Spacer(', 'Layout('):
            self.assertNotIn(node, preparation)
        self.assertNotIn('return', content.split('val colors = conversationColors()', 1)[0])
        self.assertNotIn('layout(slot.width, slot.height)', card)
        self.assertIn('DeliveryCardSurface(turnKey, colors, entrance) {', content)
        self.assertIn('val canInteract = active && prepared != null', content)
        self.assertIn('enabled = canInteract, role = Role.Button', content)
        self.assertIn('if (canInteract) menu?.let', content)
        self.assertIn('if (canInteract) preview?', content)

    def test_actions_wait_for_availability_but_not_thumbnail_or_reply_end(self):
        card = (CHAT / 'DeliveryCard.kt').read_text()
        prep = card.split('LaunchedEffect(loadFilePresentation, revision) {', 1)[1]
        self.assertLess(prep.index('actions.read(owner)'), prep.index('presentation = DeliveryCardPresentation(checked,'))
        self.assertLess(prep.index('presentation = DeliveryCardPresentation(checked,'),
                        prep.index('val initialThumbnails = actions.cardThumbnails'))
        self.assertIn('scope.claimDelivery(renderKey) && visible', card)
        self.assertIn('Modifier.deliveryEntrance(step.renderKey, active)', card)
        self.assertNotIn('正在检查文件', card)
        self.assertNotIn('presentation = null', prep)
        actions = (SRC / 'delivery/DeliveryActions.kt').read_text()
        self.assertIn('block: (DeliveryReader) -> T): T = withContext(Dispatchers.IO)', actions)
        self.assertIn('withContext(Dispatchers.IO) { sample(context, file, copy, thumbnail) }', card)
