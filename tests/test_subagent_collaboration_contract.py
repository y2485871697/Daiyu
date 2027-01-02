"""检查子代理协作界面的源码连接。"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / 'app/src/main/kotlin/app/daiyu/android'
UI = SRC / 'ui/components'


class SubAgentCollaborationContractTest(unittest.TestCase):
    def test_mode_owns_a_scoped_editor_and_picker_cannot_overwrite_another_application(self):
        dialog = (UI / 'ConversationCollaborationDialog.kt').read_text()
        self.assertIn('key(editor, current.mode, current.presetApplicationToken, canEdit())', dialog)
        self.assertIn('editor.scoped(current.presetApplicationToken)', dialog)
        self.assertIn('chooser.isCurrent(opening, chooser)', dialog)
        self.assertIn('live.presetApplicationToken == current.presetApplicationToken', dialog)
        self.assertIn('source?.beginSession()', dialog)
        self.assertEqual(1, dialog.count('editor.saveSession()'))
        self.assertIn('if (editor.saveSession() is WriteResult.Saved) dismiss()', dialog)
        self.assertIn('editor?.dispose(); source?.dispose()', dialog)
        self.assertIn('editor.applyPreset(preset.id, canApply)', dialog)
        self.assertNotIn('setEnabled(', dialog.split('private fun CollaborationGroupPicker(', 1)[1])

    def test_only_eligible_gpt_card_has_divider_and_speed(self):
        row = (UI / 'SubAgentProfileRow.kt').read_text()
        block = row.split('if (showGptSpeed) {', 1)[1].split('\n                    }', 1)[0]
        self.assertIn('HorizontalDivider(Modifier.testTag("subagent-gpt-divider-${profile.id}")', block)
        self.assertIn('SubAgentGptSpeedButton(', block)
        self.assertEqual(1, row.count('HorizontalDivider('))
        self.assertIn('Modifier.padding(top = 8.dp, bottom = 4.dp)', block)
        self.assertIn('testTag("subagent-card-${profile.id}")', row)
        source = (SRC / 'delegation/SavedCatalogSubAgentModelSource.kt').read_text()
        self.assertIn('protocol == ProviderProtocol.RESPONSES && GptServiceTier.isGptSpeedModel(record.id)', source)

    def test_chat_card_compacts_model_content_without_shrinking_action_rows(self):
        row = (UI / 'SubAgentProfileRow.kt').read_text()
        chat = row.split('} else if (LocalConversationAgentStyle.current) {', 1)[1].split('\n        } else {', 1)[0]
        self.assertIn('Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp))', chat)
        self.assertEqual(2, chat.count('.heightIn(min = 48.dp)'))
        self.assertIn('modifier = Modifier.size(48.dp)', chat)
        model = chat.split('contentDescription = "${profile.name}模型"', 1)[1]
        self.assertIn('.padding(top = 0.dp, bottom = 12.dp)', model)
        self.assertLess(model.index('.combinedClickable('), model.index('.padding(top = 0.dp'))
        self.assertNotIn('.offset(', chat)
        self.assertNotIn('.padding(vertical = 7.dp)', chat)

    def test_dialog_has_one_switch_and_no_hints_or_header_group(self):
        dialog = (UI / 'ConversationCollaborationDialog.kt').read_text()
        panel = dialog.split('private fun ColumnScope.CollaborationPanel(', 1)[1].split('private fun CollaborationGroupPicker(', 1)[0]
        for old in ('按职责自动分配任务', '点按模型切换', '使用当前配置', 'subagent-collaboration-hint', 'current.appliedPresetName'):
            self.assertNotIn(old, dialog)
        for token in ('CollaborationModes(current.mode, enabled)', '"自动组队" else "自动委派"', 'Role.Switch',
                      'editor.setEnabled(value)', 'editor.switchMode(next)', 'Text("添加成员"', '"切换协作组"', '"完成"'):
            self.assertIn(token, panel)
        self.assertEqual(1, panel.count('CollaborationSwitch('))
        self.assertIn('SubAgentProfileConfigDialog(session, scoped, providers', panel)
        self.assertIn('SubAgentProfileDraftSession.open(scoped)', panel)
        self.assertIn('ConversationAgentSheet(dismiss, useDefaultHeight = true', dialog)
        self.assertIn('directory.entries.filter { it.config.mode == current.mode }', dialog)
        self.assertIn('selected = current.appliedPresetId == preset.id', dialog)
        self.assertIn('subagent-collaboration-chooser', dialog)

    def test_both_mode_selectors_share_an_inset_track_and_keep_the_handle_above_the_title(self):
        mode = (UI / 'SubAgentCollaborationModes.kt').read_text()
        dialog = (UI / 'ConversationCollaborationDialog.kt').read_text()
        settings = (UI.parent / 'SubAgentSettingsScreen.kt').read_text()
        self.assertIn('CollaborationModes(mode, editable, select)', settings)
        for token in ('.selectableGroup()', '.clip(track).background(rail)', '.border(1.dp, stroke, pill)',
                      'enabled = enabled, role = Role.Tab', 'DaiyuPalette.switchTrack', 'collaboration-switch-thumb'):
            self.assertIn(token, mode)
        self.assertNotIn('shadowElevation', mode)
        title = dialog.split('private fun CollaborationTitle(', 1)[1].split('private fun CollaborationFooter(', 1)[0]
        self.assertLess(title.index('Column('), title.index('ConversationAgentHandle()'))
        self.assertLess(title.index('ConversationAgentHandle()'), title.index('Box('))
        self.assertIn('collaboration-title', title)

    def test_member_list_scrolls_between_switch_and_add_with_locked_footer(self):
        dialog = (UI / 'ConversationCollaborationDialog.kt').read_text()
        panel = dialog.split('private fun ColumnScope.CollaborationPanel(', 1)[1].split('private fun CollaborationGroupPicker(', 1)[0]
        order = ['subagent-collaboration-auto', 'subagent-collaboration-body', '.verticalScroll(rememberScrollState())',
                 'SubAgentProfileRow(', 'CollaborationAddMember(enabled)', 'CollaborationFooter {',
                 '切换协作组', 'subagent-collaboration-done']
        offsets = [panel.index(item) for item in order]
        self.assertEqual(sorted(offsets), offsets)
        self.assertNotIn('verticalScroll(', panel[panel.index('CollaborationAddMember(enabled)'):])
        self.assertIn('Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("subagent-collaboration-add")', panel)
        self.assertEqual(1, panel.count('var addedDraft by remember'))
        self.assertIn('testTag("subagent-collaboration-footer")', dialog)

    def test_android_fixed_add_row_regression_covers_empty_short_long_and_scroll(self):
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/CollaborationEmptyStateTest.kt').read_text()
        for required in ('listOf(false, true)', 'listOf(1f, 1.3f)', 'listOf(0, 1, 8)',
                         'Add follows the roster', 'body.bottom, rowBounds.top', 'autoBounds.bottom, body.top',
                         'Scrolling never moves the switch', 'Scrolling never moves the add row',
                         'Scrolling never moves the footer', 'bottomScroll > initialScroll',
                         'Group selection owns a separate window', 'assertEquals(before, prefs.all)'):
            self.assertIn(required, test)

    def test_android_height_and_footer_regression_covers_short_and_long_content(self):
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/BottomSheetEdgeActivityTest.kt').read_text()
        test = test.split('fun testCollaborationSheetMatchesAssistantHeightAndPinsFooterAcrossContentStates()', 1)[1]
        test = test.split('fun testAssistantUsageChoiceAndModelEditorShareFloatingInsets()', 1)[0]
        for required in ('rawBounds(node("assistant-sheet").fetchSemanticsNode()).height',
                         'listOf(0, 1, 2, 3, 4, 5)', 'listOf(1f, .8f)', 'fontScale = 1.3f',
                         'expectedHeight, surfaceBounds(surface).height, 2f)',
                         '16.dp.toPx()', '"Scrolling never moves the footer"',
                         '"Group 19"', '"subagent-card-worker-7"', 'assertEquals(before, prefs.all)',
                         'assertEquals(0, fixture.opens.get())'):
            self.assertIn(required, test)

    def test_empty_pages_roundtrip_regression_samples_both_buttons_in_one_frame(self):
        source = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/BottomSheetEdgeActivityTest.kt').read_text()
        name = 'fun testEmptyCollaborationPagesKeepFooterGeometryWhenSwitchingBackAndForth()'
        self.assertIn(name, source)
        test = source.split(name, 1)[1].split('fun testAssistantUsageChoiceAndModelEditorShareFloatingInsets()', 1)[0]
        for required in ('listOf(false, true)', 'listOf(1f, .8f)', 'fontScale = 1.3f',
                         'for (hasPreset in listOf(false, true))', 'repository.addPreset("空组")',
                         '"应用协作组空组"', '"subagent-no-presets"',
                         '"subagent-collaboration-chooser"', 'footerFrame("切换协作组")', 'repeat(2)',
                         'assertTrue(repository.snapshot(owner).profiles.isEmpty())',
                         'assertEquals(preset?.id, repository.snapshot(owner).appliedPresetId)',
                         'assertEquals(beforeOpen, prefs.all)', 'assertEquals(beforeNavigation, prefs.all)',
                         'assertEquals(1, dismissals)', 'assertEquals(0, fixture.opens.get())',
                         'minOf(secondary.height, done.height) >= px(48) - 1.5f', 'secondary.height, done.height',
                         'secondary.width, done.width', 'secondary.bottom, done.bottom',
                         'px(16), surface.bottom - done.bottom', 'px(12), done.left - secondary.right',
                         'px(16), surface.bottom - footer.bottom', 'footer.bottom, done.bottom',
                         'node("subagent-collaboration-footer")', 'return listOf(surface, footer, secondary, done)',
                         'ui.onNodeWithText(secondaryLabel).assertIsEnabled().assertHasClickAction()',
                         'node("subagent-collaboration-done").assertIsEnabled().assertHasClickAction()',
                         'awaitNodeWindowFocus(done)', 'body.bottom <= secondary.top'):
            self.assertIn(required, test)
        lookup, sample = test.split('val bounds = awaitStableWindowFrame((root as ViewRootForTest).view) {', 1)
        sample = sample.split('val (surface, body, footer, secondary, done) = bounds', 1)[0]
        self.assertIn('nodes.forEach { assertSame(root, it.root) }', lookup)
        self.assertIn('!it.layoutInfo.isPlaced || !it.layoutInfo.coordinates.isAttached', sample)
        self.assertIn('nodes.mapIndexed { index, node -> if (index == 0) surfaceBounds(node) else rawBounds(node) }', sample)
        self.assertNotIn('fetchSemanticsNode', sample)
        self.assertNotIn('Thread.sleep', test)
        self.assertNotIn('SystemClock.sleep', test)

    def test_speed_cycles_inline_and_draft_remains_uncommitted(self):
        form = (UI / 'SubAgentProfileConfigDialog.kt').read_text()
        speed = form.split('if (canEditSpeed) SubAgentSettingRow("GPT 速度"', 1)[1].split('SubAgentSettingRow("职责"', 1)[0]
        self.assertIn('session.edit { profile ->', speed)
        self.assertIn('profile.gptSpeedForModel(fallback = defaultSpeed).next()', speed)
        self.assertNotIn('divider =', speed)
        self.assertNotIn('choices =', speed)
        self.assertNotIn('Picker', speed)
        modes = (SRC / 'model/GptServiceTier.kt').read_text().split('enum class GptSpeedMode {', 1)[1].split(';', 1)[0]
        self.assertLess(modes.index('NORMAL'), modes.index('FAST'))
        self.assertLess(modes.index('FAST'), modes.index('ULTRA_FAST'))
        self.assertIn('"标准"', (UI / 'SubAgentThinkingSpeedAnimation.kt').read_text())

    def test_card_draft_and_commit_use_the_exact_saved_model_speed(self):
        projection = (SRC / 'delegation/SavedCatalogSubAgentModelSource.kt').read_text()
        self.assertIn('defaultGptSpeed = record.settings.requestOptions.speedMode ?: GptSpeedMode.NORMAL', projection)
        profile = (SRC / 'delegation/SubAgentProfile.kt').read_text()
        self.assertIn('gptSpeed ?: fallback', profile)
        button = (UI / 'SubAgentGptSpeedButton.kt').read_text()
        self.assertIn('profile.gptSpeedForModel(fallback = boundModel.defaultGptSpeed)', button)
        form = (UI / 'SubAgentProfileConfigDialog.kt').read_text()
        self.assertIn('draft.gptSpeedForModel(fallback = defaultSpeed)', form)
        self.assertIn('profile.gptSpeedForModel(fallback = defaultSpeed).next()', form)
        editor = (UI / 'ConversationSubAgentEditor.kt').read_text()
        self.assertIn('old.gptSpeedForModel(fallback = model.defaultGptSpeed).next()', editor)
        commit = editor.split('suspend fun commitProfileDraft(', 1)[1].split('fun removeProfileDraft(', 1)[0]
        self.assertNotIn('confirmedDraft', commit)
        self.assertIn('val confirmed = draft.copy(parallelLimit =', commit)
        self.assertIn('old.profiles + confirmed', commit)
        self.assertIn('if (it.id == draft.id) confirmed else it', commit)
        confirmed = commit.split('val confirmed = draft.copy(', 1)[1].split(')\n', 1)[0]
        self.assertNotIn('gptSpeed =', confirmed)
        self.assertNotIn('repository.modelDefaults(', editor)
        self.assertNotIn('gptSpeedByModel', profile)
        runtime = (SRC / 'delegation/SavedSubAgentRuntimeBindings.kt').read_text()
        self.assertIn('profile.gptSpeed?.takeIf { supportsGptSpeedBinding(provider, model) }', runtime)

    def test_role_indicators_are_not_buttons(self):
        icon = (UI / 'SubAgentRoleIcon.kt').read_text()
        for role, glyph in (('implementation', 'Build'), ('review', 'FactCheck'),
                            ('image_generation', 'Image'), ('video_generation', 'Videocam')):
            self.assertIn(f'"{role}" -> Icons.Rounded.{glyph}', icon)
        for removed in ('clickable', 'onClick', 'IconButton', 'Role.Button'):
            self.assertNotIn(removed, icon)
        dialog = (UI / 'ConversationCollaborationDialog.kt').read_text()
        self.assertNotIn('已应用：', dialog)
        self.assertNotIn('onAuthorizeSavedModel', dialog)
        self.assertNotIn('subagent-authorize-', dialog)

    def test_new_form_rows_are_compact_and_use_the_model_icon_accent(self):
        row = (UI / 'SubAgentSettingRow.kt').read_text()
        chat, legacy = row.split('        return\n    }', 1)
        self.assertIn('.heightIn(min = 48.dp)', chat)
        self.assertIn('Icon(icon, null, Modifier.size(20.dp), tint = colors.accent)', chat)
        self.assertIn('Text(label, Modifier.widthIn(min = 72.dp, max = 100.dp)', chat)
        self.assertIn('Column(Modifier.weight(1f), horizontalAlignment = Alignment.End)', chat)
        self.assertIn('textAlign = TextAlign.End', chat)
        self.assertIn('Icons.AutoMirrored.Rounded.KeyboardArrowRight', chat)
        self.assertIn('if (label != "模型" && !badge.isNullOrBlank()) Text(badge', chat)
        self.assertIn('badge: String? = null', row)
        self.assertIn('if (!badge.isNullOrBlank()) Surface', legacy)
        self.assertIn('trailing?.invoke()', chat)
        self.assertIn('enabled = enabled, role = Role.Button, onClick = onClick, onLongClick = onLongClick', chat)
        self.assertIn('indication = null', chat)
        self.assertIn('if (divider) HorizontalDivider', chat)
        for removed in ('background(', '.border(', 'daiyuIconColor(', 'val thinking', 'if (!speed)'):
            self.assertNotIn(removed, chat)
        self.assertIn('val accent = conversationAgentColors().accent', legacy)
        self.assertIn('tint = accent.copy(alpha = alpha)', legacy)
        self.assertNotIn('daiyuIconColor(icon)', legacy)

    def test_new_form_keeps_sheet_centered_title_and_transparent_floating_labels(self):
        form = (UI / 'subagent/ConversationAgentForm.kt').read_text()
        self.assertIn('ConversationAgentSheet(onDismiss, modifier = Modifier.heightIn(max = maximumHeight))', form)
        self.assertIn('ConversationAgentHandle()', form)
        self.assertIn('textAlign = TextAlign.Center', form)
        field = form.split('@Composable internal fun ConversationAgentField', 1)[1]
        self.assertIn('Box(Modifier.fillMaxWidth().padding(top = halfLabelHeight, bottom = 8.dp))', field)
        self.assertIn('.offset(y = -halfLabelHeight)', field)
        self.assertIn('.onSizeChanged { labelSize = it }', field)
        self.assertIn('clipOp = ClipOp.Difference', field)
        self.assertIn('LocalLayoutDirection.current == LayoutDirection.Rtl', field)
        self.assertIn('cursorBrush = imeCursorBrush(colors.accent)', field)
        self.assertIn('enabled = enabled, singleLine = true, keyboardOptions = keyboardOptions', field)
        self.assertNotIn('.background(', field)
        self.assertNotIn('Color.White', field)
        shared = (UI / 'SubAgentProfileConfigDialog.kt').read_text()
        self.assertNotIn('draft.enabled', shared)
        for label in ('模型', 'GPT 速度', '职责', '任务分工', '思考深度', '默认分辨率'):
            self.assertIn(f'SubAgentSettingRow("{label}"', shared)
        self.assertIn('choices = "role"', shared)
        self.assertIn('choices = "tier"', shared)
        self.assertIn('if (canEditSpeed)', shared)
        self.assertIn('if (draft.supportsTaskTier)', shared)

    def test_config_body_has_no_extra_dividers_or_enable_control(self):
        form = (UI / 'SubAgentProfileConfigDialog.kt').read_text()
        body = form.split('SubAgentConfigurationWindow(title =', 1)[1].split('SubAgentDraftDialogActions(ready', 1)[0]
        self.assertNotIn('divider =', body)
        self.assertNotIn('HorizontalDivider(', body)
        self.assertNotIn('Text("启用"', body)
        self.assertNotIn('ConversationAgentSwitch(', body)
        self.assertNotIn('copy(enabled =', body)
        footer = form.split('private fun SubAgentDraftDialogActions', 1)[1]
        self.assertEqual(1, footer.count('HorizontalDivider('))

    def test_config_fields_center_editable_content_and_keep_only_the_outline(self):
        field = (UI / 'subagent/ConversationAgentForm.kt').read_text().split('@Composable internal fun ConversationAgentField', 1)[1]
        self.assertIn('decorationBox = { editor ->', field)
        self.assertIn('Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 10.dp)', field)
        self.assertIn('contentAlignment = Alignment.CenterStart', field)
        self.assertIn('Box(Modifier.testTag("subagent-field-editor:$label")) { editor() }', field)
        self.assertEqual(1, field.count('drawRoundRect('))
        self.assertIn('drawRoundRect(colors.line', field)
        self.assertNotIn('colors.field', field)
        self.assertNotIn('.background(', field)
        self.assertIn('clipOp = ClipOp.Difference', field)
        self.assertIn('LocalLayoutDirection.current == LayoutDirection.Rtl', field)

    def test_form_and_footer_use_available_space_not_fixed_footer_budget(self):
        form = (UI / 'SubAgentProfileConfigDialog.kt').read_text()
        self.assertIn('.weight(1f, fill = false).heightIn(max = 520.dp).testTag("subagent-config-body").verticalScroll', form)
        self.assertNotIn('profileDialogScrollableBody', form)
        self.assertIn('.height(IntrinsicSize.Min)', form)
        style = (UI / 'subagent/ConversationAgentStyle.kt').read_text()
        self.assertIn('defaultMinSize(minHeight = 48.dp)', style)
        self.assertIn('Box(Modifier.size(48.dp).then', style)
        field = (UI / 'subagent/ConversationAgentForm.kt').read_text()
        self.assertIn('.heightIn(min = 48.dp)', field)
        self.assertNotIn('drawRoundRect(colors.field', field)
        self.assertIn('clipOp = ClipOp.Difference', field)

    def test_chat_speed_is_a_compact_tag_without_shrinking_settings_controls(self):
        speed = (UI / 'SubAgentGptSpeedButton.kt').read_text()
        chat, settings = speed.split('Row(modifier = (if (chatStyle)', 1)[1].split('.semantics(mergeDescendants', 1)[0].split('else modifier', 1)
        self.assertIn('heightIn(min = 24.dp)', chat)
        self.assertNotIn('48.dp', chat)
        self.assertIn('clip(chipShape).background(chatColors.soft).border(1.dp, chatColors.line, chipShape)', chat)
        self.assertIn('SubAgentGptSpeedMinTouchSize', settings)
        self.assertIn('private val SubAgentGptSpeedMinTouchSize = 48.dp', speed)
        self.assertIn('fontSize = if (chatStyle) 10.sp', speed)
        self.assertIn('lineHeight = if (chatStyle) 16.sp', speed)
        clickable = speed.index('.combinedClickable(')
        padding = speed.index('.then(if (chatStyle) Modifier.padding(horizontal = 8.dp, vertical = 3.dp)')
        self.assertLess(clickable, padding)
        self.assertIn('editor?.cycleGptSpeed(profile.id, profile.providerId, profile.modelId, expected = profile)', speed)
        self.assertIn('model?.takeIf { supportsGptSpeedBinding(provider, it) }', speed)
        self.assertIn('} ?: return', speed)

    def test_passive_role_uses_a_small_glyph_not_a_button_sized_slot(self):
        role = (UI / 'SubAgentRoleIcon.kt').read_text()
        self.assertIn('slotSize: Dp = 24.dp', role)
        self.assertIn('Box(Modifier.size(slotSize)', role)
        self.assertIn('Modifier.size(16.dp).testTag("subagent-role-glyph-${profile.id}")', role)
        self.assertNotIn('size(40.dp)', role)
        self.assertNotIn('size(22.dp)', role)

    def test_choice_content_has_bounded_scroll_without_column_scope_weight(self):
        form = (UI / 'SubAgentProfileConfigDialog.kt').read_text()
        choices = form.split('SubAgentChoiceWindow(title = when (field)', 1)[1]
        body = choices.split('options.forEach', 1)[0]
        self.assertIn('Column(Modifier.fillMaxWidth())', body)
        self.assertNotIn('.verticalScroll(', body)
        self.assertNotIn('.weight(', body)
        window = (UI / 'subagent/ConversationAgentChoice.kt').read_text()
        self.assertIn('content: @Composable () -> Unit', window)
        self.assertIn('OptionSelectionSheet(title, onDismiss) { content() }', window)
        sheet = (UI / 'OptionSelectionSheet.kt').read_text()
        self.assertIn('.verticalScroll(rememberScrollState()).selectableGroup()', sheet)
        self.assertIn('ChatSelectionSheet(title = title', sheet)

    def test_existing_model_picker_is_shared_with_identity_safe_display(self):
        picker = (UI / 'subagent/SubAgentModelPicker.kt').read_text()
        self.assertIn('ChatModelPicker(', picker)
        self.assertIn('ModelCatalogEntryUi(it.id, it.displayName, it.apiModelId)', picker)
        self.assertIn('onSelectOtherProvider = { provider, model -> select(provider, model) }', picker)
        self.assertNotIn('AlertDialog', picker)
        self.assertFalse((UI / 'subagent/ConversationSubAgentModels.kt').exists())
        shared = (SRC / 'ui/screens/chat/conversation/ChatModelPicker.kt').read_text()
        self.assertIn('ModelBrandIcon(model.apiModelId', shared)
        self.assertIn('it.apiModelId.contains(search, true)', shared)
        self.assertIn('model.id == state.current', shared)
        self.assertIn('onSelect(model.id)', shared)

    def test_obsolete_approval_backend_is_removed(self):
        binding = (SRC / 'delegation/SavedSubAgentRuntimeBindings.kt').read_text()
        for stale in ('approvals', 'authorizePrimaryModel', 'authorizeSavedModel', 'loadSettings'):
            self.assertNotIn(stale, binding)
        controller = (SRC / 'ChatController.kt').read_text()
        main = (SRC / 'MainActivity.kt').read_text()
        self.assertNotIn('bindChildSavedModel', controller)
        self.assertNotIn('childAuthorizationEpoch', main)
        for path in ('MainActivity.kt', 'ChatController.kt', 'ui/components/ConversationCollaborationDialog.kt'):
            source = (SRC / path).read_text()
            for stale in ('authorizePrimaryModel', 'authorizeSavedModel', 'onAuthorizeSavedModel', 'revokeChildSavedModel'):
                self.assertNotIn(stale, source)
        self.assertIn('val saved = ModelFactory.snapshot(resolveSavedModel(profile.providerId, profile.modelId))', binding)
        self.assertIn('require(saved.model == model.modelId)', binding)
        self.assertIn('require(if (peer) profile.isPeer else profile.role in setOf("implementation", "review"))', binding)
        self.assertIn('peer -> ChildModelRole.PEER', binding)
        self.assertIn('binding.profile.role == "implementation" -> ChildModelRole.IMPLEMENTATION', binding)
        self.assertIn('else -> ChildModelRole.REVIEW', binding)
        self.assertIn('if (peer) return@associate binding.profile.id to original', binding)

    def test_both_new_request_paths_freeze_and_check_without_mutating_old_definitions(self):
        controller = (SRC / 'ChatController.kt').read_text()
        self.assertIn('models.isCurrent()', controller)
        self.assertIn('childPreparation.isCurrent()', controller)
        direct = controller.split('private fun directChildTaskPinned(', 1)[1].split('private fun pruneBackgroundRuns()', 1)[0]
        self.assertEqual(1, direct.count('freezeSavedChildModels(key, runModel = factory)'))
        self.assertIn('directChildFactory = factory', direct)
        self.assertLess(direct.index('models.isCurrent()'), direct.index('database.send('))
        self.assertIn('Rejected("child_model_configuration_changed")', direct)
        prepared = controller.split('private fun sendPrepared(', 1)[1]
        self.assertEqual(1, prepared.count('freezeSavedChildModels(key, requireAvailableSelection = true, runModel = childRunFactory)'))
        for entry in (direct, prepared):
            self.assertIn('sessionModel?.invoke(provider, assistantContext,', entry)
            self.assertIn('assistantModel?.invoke(provider, assistantContext)', entry)
            self.assertIn('UsageRecorder.wrap(messageImages.wrap(delegate, provider), provider)', entry)
        self.assertLess(prepared.index('childPreparation.isCurrent()'), prepared.index('val mayCommit=synchronized(this)'))
        failure = prepared.split('childPreparation.isCurrent()', 1)[1].split('\n        }', 1)[0]
        self.assertIn('closeUnacceptedTools(token, tools, conversation?.id, conversationId)', failure)
        self.assertIn('return null', failure)
        helper = controller.split('private fun freezeSavedChildModels', 1)[1].split('internal fun savedSubAgentProviders', 1)[0]
        for check in ('ownerState(key)', 'snapshot(key) == config', 'providers.snapshot().revision == registryRevision', 'it == revision'):
            self.assertIn(check, helper)
        binding = (SRC / 'delegation/SavedSubAgentRuntimeBindings.kt').read_text()
        create = binding.split('original = ChildModelDefinition(', 1)[1]
        original, _ = create.split('\n            fun taskDefinition(): ChildModelDefinition {', 1)
        self.assertIn('runModel(binding.child)', original)
        self.assertIn('selection = binding.child', original)
        self.assertIn('latest = if (peers == null || refreshPeers == null) null', original)
        self.assertIn('peers.selection(binding.profile.id, original) === original', original)
        self.assertIn('freezeSavedChildModels(key, hotUpdates = false, expectedPeers = expected', helper)
        peer = (SRC / 'delegation/PeerRequestBindings.kt').read_text()
        for guard in ('updated.keys == ids', 'updated.isCurrent()', 'model.profileId == id',
                      'model.role == ChildModelRole.PEER', 'ticket == revision', 'lifetime?.invoke(member.id)',
                      'event.kind != ConversationSubAgentPreferences.CommitKind.EDIT'):
            self.assertIn(guard, peer)
        self.assertNotIn('.scheduling(', peer)
        self.assertNotIn('resolveSavedModel', original)
        self.assertIn('child_profile_removed_or_role_changed', create)
        self.assertNotIn('else original', create)
        latest = create.split('latest = { synchronized(lock) {', 1)[1].split('}, selection = binding.child', 1)[0]
        self.assertIn('check(currentBinding()) { "child_profile_removed_or_role_changed" }', latest)
        self.assertIn('check(profile.role == binding.profile.role)', latest)
        self.assertLess(latest.index('val resolved = latestModel(profile.id)'), latest.index('check(latestConfig() == next'))
        self.assertIn('guard.current()?.revision == guardBefore?.revision', latest)
        self.assertIn('resolved.also { last = it }', latest)
        self.assertIn('if (deletedSelection()) last else throw failure', latest)
        self.assertNotIn('resolveSavedModel', latest)


if __name__ == '__main__':
    unittest.main()
