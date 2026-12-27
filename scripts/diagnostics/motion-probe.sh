# Sourced only by the independent diagnostic workflow on a disposable emulator.
# The main build's smoke and release stages never run these commands.
diagnostic_ime() {
# Android 37 can report a null default on the first boot before the SDK image
# finishes provisioning. Do not set a keyboard or weaken the post-reboot cmp.
if [[ ${SMOKE_DIAGNOSTIC:-} == true && $api -ge 31 ]]; then
  adb_stage ime-provisioning 40 shell 'for i in $(seq 1 30); do
    value=$(settings get secure default_input_method)
    echo "$value"
    case "$value" in */*) exit 0;; esac
    sleep 1
  done; exit 1' > smoke/ime-provisioning.txt
fi
}
diagnostic_motion_start() {
  # Only the isolated synthetic real-clock probe on the disposable cloud emulator.
  motion_trace=false
  local config=motion-timeline.pbtxt
  if [[ ${SMOKE_DIAGNOSTIC:-} == true && $api -ge 31 && ${SMOKE_DRAG_TIMELINE:-} == true &&
        ( $test_classes == 'app.daiyu.android.ArchiveMotionFramesTest#testRealClockSustainedHistory' ||
          $test_classes == 'app.daiyu.android.SidebarSwitchReplayTest#testRunningDrawerTravel' ) ]]; then
    # Do not change the animation settings, clocks or gesture sequence for the drag replay.
    motion_trace=true
    config=motion-drag.pbtxt
  fi
  if [[ ${SMOKE_DIAGNOSTIC:-} == true && $api -ge 31 &&
        ( $test_classes == 'app.daiyu.android.ArchiveMotionFramesTest#testRealClockArchiveAndNavigation' ||
          $test_classes == 'app.daiyu.android.ArchiveMotionFramesTest#testRealClockRetainedPixelProbe' ||
          $test_classes == 'app.daiyu.android.ArchiveMotionFramesTest#testRealClockLiveCrossover' ||
          $test_classes == 'app.daiyu.android.ArchiveMotionFramesTest#testRealClockEntryCrossover' ||
          $test_classes == 'app.daiyu.android.ArchiveMotionFramesTest#testRealClockPreparedEntry' ||
          $test_classes == 'app.daiyu.android.ArchiveMotionFramesTest#testRealClockRichTailWork' ) ]]; then
    motion_trace=true
    for key in animator_duration_scale transition_animation_scale window_animation_scale; do
      adb_stage motion-scale 10 shell settings put global "$key" 1.0
      value=$(adb_stage motion-readback 10 shell settings get global "$key" | tr -d '\r')
      printf '%s=%s\n' "$key" "$value" >> smoke/animation-scales.txt
      [[ $value =~ ^1(\.0+)?$ ]]
    done
  fi
  if $motion_trace; then
    motion_path=/data/misc/perfetto-traces/daiyu-motion.perfetto-trace
    # Feed the config on stdin: perfetto's SELinux domain cannot traverse shell_data_file.
    adb_stage motion-start 30 shell -T perfetto --background-wait --txt -c - -o "$motion_path" \
      < "$SCRIPT_DIR/diagnostics/$config" > smoke/motion-start.txt
    motion_pid=$(tr -d '\r' < smoke/motion-start.txt | grep -E '^[0-9]+$' | tail -1)
    # --background-wait already confirmed data-source startup. The shell has
    # no permission to signal perfetto, even for a signal-zero liveness probe.
    [[ $motion_pid =~ ^[1-9][0-9]*$ ]]
  fi
}
diagnostic_motion_stop() {
  if $motion_trace; then
    adb_stage motion-stop 10 shell trigger_perfetto daiyu_motion_done
    adb_stage motion-flush 20 shell "while test -d /proc/$motion_pid || ! test -s $motion_path; do sleep 0.2; done"
    adb_stage motion-pull 30 pull "$motion_path" smoke/motion.perfetto-trace
  fi
}
