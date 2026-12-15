"""Static OAuth wiring guards; protocol JVM tests own executable token/callback coverage."""
from pathlib import Path
import unittest,xml.etree.ElementTree as ET
R=Path(__file__).resolve().parents[1];M=R/'app/src/main/kotlin/app/daiyu/android'
def read(p):return (M/p).read_text()
class OAuthContract(unittest.TestCase):
 def test_real_ui_launcher(self):
  s=read('ui/screens/settings/ProviderManagementRoute.kt');self.assertIn('onOAuth = {',s);self.assertIn('oauthLauncher.launch(',s);self.assertIn('.putExtra("attempt", oauthAttempt)',s)
 def test_one_shot_result_resumes_with_new_permit(self):
  s=read('ui/screens/settings/ProviderManagementRoute.kt');a=s.index('LaunchedEffect(resumed, permit, oauthReturned)');b=s.index('LaunchedEffect(resumed, permit, busy',a);body=s[a:b]
  self.assertLess(body.index('withContext(Dispatchers.IO)'),body.index('oauthReturned = false'));self.assertIn('sameRegistry && current(permit) &&',body);self.assertIn('oauthAttempt == null && !oauthReturned',s)
  self.assertIn('if (resumed && current(permit) && oauthReturned)',body)
  self.assertIn('oauthAttempt != attempt || oauthDraft !== target || oauthResult != auth || !oauthReturned',body)
  self.assertIn('repo.snapshot().revision == revision',body)
  self.assertIn('auth != null && attempt != null && sameRegistry && current(permit) &&',body)
  self.assertIn('target != null && creating === target && target.oauthOnly && target.registration.registeredSlot == null',body)
  self.assertIn('} else discardOAuth(auth)',body)
  self.assertLess(body.index('target.attachOAuth(auth)'),body.index('oauthReturned = false'))
 def test_oauth_receipt_binds_visit_and_draft_without_resume_authority(self):
  s=read('ui/screens/settings/ProviderManagementRoute.kt')
  receipt=s.split('ActivityResultContracts.StartActivityForResult()) { result ->',1)[1].split('fun current(',1)[0]
  self.assertIn('oauthAttempt != null && (data == null || data.getStringExtra("attempt") == oauthAttempt)',receipt)
  self.assertIn('visit.get() && oauthDraft != null && creating === oauthDraft',receipt)
  self.assertIn('if (result.resultCode == android.app.Activity.RESULT_OK) oauthResult = auth else discardOAuth(auth)',receipt)
  self.assertIn('oauthReturned = true',receipt);self.assertIn('} else { discardOAuth(auth) }',receipt)
  for gate in ('ownerCheck(', 'current(', 'resumed', 'permit', 'attachOAuth('):self.assertNotIn(gate,receipt)
  self.assertIn('lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && ownerCheck()',s)
  back=s.split('fun back(discard: Boolean = false) {',1)[1].split('PageBackStack(',1)[0]
  self.assertIn('oauthAttempt = null; oauthRegistryRevision = null; oauthReturned = false; oauthDraft = null',back)
  self.assertIn('discardOAuth(oauthResult); oauthResult = null',back);self.assertIn('clearPrompts()',back)
  dispose=s.split('DisposableEffect(lifecycle)',1)[1].split('LaunchedEffect(resumed, permit, oauthReturned)',1)[0].split('onDispose {',1)[1]
  for cleanup in ('oauthAttempt = null', 'oauthDraft = null', 'discardOAuth(oauthResult)', 'oauthResult = null', 'visit.set(false)', 'permit.revoke()', 'creating?.revoke()'):self.assertIn(cleanup,dispose)
 def test_settings_vault_ref_is_not_backup_field(self):
  s=read('storage/ModelSettings.kt');self.assertIn('previousConnection.oauth != settings.oauth',s);self.assertIn('listOf("oauth-reference", "request-options"',s)
  keys=s.split('private val configurationFields = ',1)[1].split('\n',1)[0];self.assertNotIn('oauth',keys)
  self.assertIn('require(apiKey.isEmpty())',s)
 def test_snapshot_both_directions(self):
  s=read('model/ProviderSnapshot.kt');self.assertIn('oauth = oauth,',s);self.assertIn('oauth = settings.oauth,',s);self.assertIn('oauth == other.oauth',s)
 def test_every_post_uses_same_auth_and_codex_policy(self):
  s=read('model/ResponsesModel.kt');self.assertEqual(2,s.count('val authentication = authHeaders()'));self.assertIn('if (settings.oauth != null) app.daiyu.android.model.oauth.CodexRequestPolicy.apply(request, settings.requestOptions.speedMode, preserveReasoning = summaryRequest)',s)
  post=s.split('val pendingPost = post',1)[1]
  auth=post.index('val authentication = authHeaders()')
  opened=post.index('val conn = ModelHttpTransport.open(URL(finalUrl), connect, beforeConnect, settings.endpoint)')
  headers=post.index('authentication.forEach { (name, value) -> conn.setRequestProperty(name, value) }')
  self.assertLess(post.index('pendingPost.consume(approval)'),auth)
  self.assertLess(auth,opened);self.assertLess(opened,headers)
 def test_catalog_propagates_auth_and_exact_url(self):
  s=read('model/catalog/ModelCatalogService.kt');self.assertIn('oauth = settings.oauth',s)
  s=read('model/catalog/RemoteModelFetcher.kt');self.assertIn('$baseUrl/models?client_version=',s);self.assertIn('oauthHeaders?.forEach',s);self.assertIn('connection.instanceFollowRedirects = false',s)
 def test_activity_not_exported_and_no_javascript_bridge(self):
  root=ET.parse(R/'app/src/main/AndroidManifest.xml').getroot();ns='{http://schemas.android.com/apk/res/android}'
  item=next(x for x in root.find('application').findall('activity') if x.get(ns+'name')=='.model.oauth.CodexLoginActivity');self.assertEqual('false',item.get(ns+'exported'))
  s=read('model/oauth/CodexLoginActivity.kt');self.assertNotIn('addJavascriptInterface',s);self.assertIn('MIXED_CONTENT_NEVER_ALLOW',s);self.assertIn('withContext(Dispatchers.IO + NonCancellable) { auth =',s)
 def test_no_token_or_callback_material_in_preferences(self):
  s=read('model/oauth/CodexTokenStore.kt');self.assertIn('AES/GCM/NoPadding',s);self.assertIn('cipher.updateAAD(auth.id.toByteArray())',s)
  self.assertNotIn('putString("access_token"',s);self.assertNotIn('verifier',s);self.assertNotIn('state',s)
 def test_save_pause_lifetime_and_no_stub_oauth(self):
  s=read('ui/screens/settings/ProviderManagementRoute.kt');self.assertIn('newProvider.registration.beginSave()',s);self.assertIn('newProvider.registration.finishSave()',s);self.assertIn('newProvider.registration.registered(added.slotId)',s)
  onpause=s.split('if (event == Lifecycle.Event.ON_PAUSE)',1)[1].split('else if (event == Lifecycle.Event.ON_RESUME)',1)[0];self.assertNotIn('creating?.revoke()',onpause)
 def test_summary_accepts_oauth_and_keeps_api_key_wire_cap(self):
  s=read('model/SummaryProviderFactory.kt');self.assertNotIn('require(snapshot.oauth == null)',s)
  self.assertIn('if (snapshot.oauth == null) body.put(',s)
  self.assertIn('provider.apiKey.isBlank() && provider.oauth == null',read('context/SummaryProfileStore.kt'))
  self.assertIn('outputBudget?.validateTerminal(texts)',read('context/ProviderSummaryModel.kt'))
  self.assertIn('settings.requestOptions.codex || settings.oauth != null',read('context/ManualSummaryTargets.kt'))
  self.assertIn('summarySettings(frozen.settings)',read('context/CatalogSummaryExecutionPolicy.kt'))
  self.assertIn('editing.settings.oauth != null || editing.settings.apiKey.isNotBlank()',read('MainActivity.kt'))
if __name__ == '__main__':
 unittest.main()
