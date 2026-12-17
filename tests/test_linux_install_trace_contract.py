from pathlib import Path
import unittest

BASE = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android'
INSTALL = BASE / 'terminal/install'


class LinuxInstallTraceContract(unittest.TestCase):
    def test_export_has_a_separate_bounded_epoch_fenced_buffer_and_clear(self):
        runtime = (BASE / 'diagnostics/RuntimeDiagnostics.kt').read_text()
        store = (BASE / 'diagnostics/DiagnosticLogStore.kt').read_text()
        self.assertIn('"linux_install_attempts", RuntimeDiagnostics.exportLinuxInstalls()', store)
        self.assertIn('LINUX_INSTALL_LIMIT = 96', runtime)
        self.assertIn('retainAttempt(LINUX_INSTALL_FILE, LINUX_INSTALL_LIMIT, epoch, row)', runtime)
        self.assertIn('exportAttempts(LINUX_INSTALL_FILE, LINUX_INSTALL_LIMIT)', runtime)
        self.assertIn('LINUX_INSTALL_FILE', runtime.split('fun clear()')[1])
        self.assertIn('enabled && epoch == generation.get()', runtime.split('private fun retainAttempt')[1])

    def test_each_stage_precedes_its_effect_and_failure_precedes_auto_discard(self):
        source = (INSTALL / 'RootlessLinuxInstaller.kt').read_text().split('fun install(approval:')[1]
        offsets = [source.index(text) for text in (
            'Step.DOWNLOAD', 'downloader.download(', 'Step.VERIFY', 'verifyArchive(',
            'Step.EXTRACT', 'extraction.extract(', 'Step.SHELL', 'validateShell(stage)',
            'Step.PROBE', 'probe(prepared.', 'Step.PUBLISH', 'cancellation.publish {')]
        self.assertEqual(sorted(offsets), offsets)
        coordinator = (INSTALL / 'LinuxInstallCoordinator.kt').read_text()
        worker = coordinator.split('val result = runCatching { operation(trace) }')[1]
        self.assertLess(worker.index('trace?.finish(result)'), worker.index('mutable.value = result.fold'))
        for step in ('REGISTER', 'SELECT', 'COMPLETE'):
            self.assertIn(f'trace?.enter(Step.{step})', coordinator)

    def test_probe_unknown_is_not_success_or_raw_output(self):
        trace = (INSTALL / 'LinuxInstallTrace.kt').read_text()
        self.assertIn('LinuxInstallProbeUnknown || state?.unknown == true -> "UNKNOWN"', trace)
        self.assertIn('generateSequence(failure) { it.cause }.take(5)', trace)
        self.assertIn('http.matchEntire(', trace)
        self.assertIn('else -> "UNSPECIFIED"', trace)
        for unsafe in ('.stdout', '.rootfs', '.path', '.uri', '.stackTrace', 'put("reason", failure.message',
                       'put("distribution", distribution)', 'put("startup", startup)'):
            self.assertNotIn(unsafe, trace)

    def test_download_milestones_and_bounded_read_only_recovery(self):
        source = (INSTALL / 'VerifiedArtifactDownloader.kt').read_text()
        order = [source.index(item) for item in (
            'current.responseCode', 'Step.DOWNLOAD_HEADERS', 'connection.contentLengthLong',
            'Step.DOWNLOAD_BODY', 'connection.inputStream', 'if (total == 0L) cancellation.trace?.enter',
            'Step.DOWNLOAD_FIRST_WRITE', 'output.write(bytes', 'Step.DOWNLOAD_SYNC', 'channel.force(true)')]
        self.assertEqual(order, sorted(order))
        trace = (INSTALL / 'LinuxInstallTrace.kt').read_text()
        for key, value in [('retained_unknown', 'it'), ('disk_unknown', 'it'), ('published_seen', 'it'),
                           ('writer_lock', 'it.lock.name'), ('staging', 'it.staging.name'),
                           ('archive_size', 'it.archive.name'), ('other_residue', 'it.other')]:
            self.assertIn(f'put("{key}", {value})', trace)
        source = (INSTALL / 'RootlessLinuxInstaller.kt').read_text()
        observer = source.split('private fun describeResidue(')[1].split('private fun checkGeneration(')[0]
        self.assertIn('BasicFileAttributes::class.java, NOFOLLOW_LINKS', observer)
        for effect in ('delete', 'mkdir', 'readBytes(', 'readText(', 'walkFileTree', 'directorySync(', 'publishRequest('):
            self.assertNotIn(effect, observer)

    def test_preflight_tracks_last_check_before_download_without_writing_extra_events(self):
        coordinator = (INSTALL / 'LinuxInstallCoordinator.kt').read_text().split('private class RootlessInstallTransactions')[1]
        source = coordinator.split('override fun install(')[1].split('override fun confirmPublishedDurability')[0]
        source += (INSTALL / 'RootlessLinuxInstaller.kt').read_text().split('fun install(approval:')[1]
        markers = ('Preflight.REQUEST_JOURNAL', 'installer.rememberRequest(prepared)', 'Preflight.APPROVAL',
                   'installer.approveDownloadAndInstall(prepared)', 'approval.consume(owner)',
                   'Preflight.CLEANUP_CHECK', 'check(!pendingCleanups.', 'Preflight.PARENT_DIRECTORY',
                   'secureDirectory(parent)', 'Preflight.WRITER_LOCK', 'fileOps.createPrivateDirectory(lock)',
                   'Preflight.TARGET_CHECK', 'check(!exists(prepared.targetRootfs))', 'Preflight.HELPERS',
                   'validateHelpers(prepared.installation, cancellation)', 'Preflight.STAGING_DIRECTORY',
                   'fileOps.createPrivateStaging(parent)', 'Step.DOWNLOAD', 'downloader.download(')
        positions = [source.index(marker) for marker in markers]
        self.assertEqual(sorted(positions), positions)
        self.assertNotIn('trace?.enter(', source.split('Preflight.REQUEST_JOURNAL')[1].split('trace?.enter(LinuxInstallTrace.Step.DOWNLOAD)')[0])
        trace = (INSTALL / 'LinuxInstallTrace.kt').read_text()
        self.assertIn('if (step == Step.INSTALL) preflight?.let { row.put("preflight", it.name) }', trace)

    def test_chroot_failure_keeps_fixed_components_and_bounded_metadata_only(self):
        terminal = INSTALL.parent
        backend = (terminal / 'TerminalBackend.kt').read_text()
        trust = (terminal / 'ChrootTransportTrust.kt').read_text()
        trace = (INSTALL / 'LinuxInstallTrace.kt').read_text()
        self.assertIn('SU("/system/bin/su"), CHROOT("/system/bin/chroot"), ENV("/system/bin/env"), SH("/system/bin/sh")', trust)
        self.assertIn('requireNotNull(transports[file.path])', backend)
        self.assertIn('return ChrootTransportTrust.fixedIdentity(component)', backend)
        self.assertIn('identity(File(component.location), component)', trust)
        self.assertIn('IllegalStateException("linux_chroot_transport_unavailable")', trust)
        self.assertIn('errno?.takeIf { it in 1..4095 }', trust)
        self.assertIn('"linux_chroot_transport_unavailable" -> "CHROOT_TRANSPORT"', trace)
        for token in ('Check.LSTAT_COMPONENT', 'Check.LSTAT_ANCESTOR', 'Check.LSTAT_LINK_TARGET',
                      'Check.READLINK', 'Check.FILE_OWNER', 'Check.FILE_WRITABLE', 'Check.EXECUTABLE'):
            self.assertIn(token, trust)
        for field in ('"transport_component", transport.component.name', '"transport_check", transport.check.name',
                      '"transport_errno", it'):
            self.assertIn('put(' + field + ')', trace)
        for unsafe in ('.location', 'transport.message', 'transport.toString()', 'transport.cause'):
            self.assertNotIn(unsafe, trace)
