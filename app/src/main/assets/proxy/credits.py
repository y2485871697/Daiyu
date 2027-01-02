def daily_credit_book():
    from wbspy.credit_book import CreditBook
    from wbspy.store import account_key

    # Keep only bounded daily reason counts, not package identifiers or responses.
    meter = contextvars.ContextVar('buddy_meter', default=None)

    class DailyBook(CreditBook):
        def record(self, doc, report):
            if doc.channel_id != 'buddy':
                return super().record(doc, report)
            token = meter.set(report.get('counters') or {})
            try:
                return super().record(doc, report)
            finally:
                meter.reset(token)

        def _save(self, accounts, options):
            # CreditBook replaces counters only for metered samples. Commit the
            # daily delta under its lock, atomically with the cumulative value.
            for key, row in accounts.items():
                old = self.accounts.get(key, {})
                if row is old:
                    continue
                metered = row.get('counters') is not old.get('counters')
                now = row['at']
                before = old.get('meter_at', old.get('at', 0))
                day = datetime.date.fromtimestamp(now / 1000)
                start = str(day - datetime.timedelta(days=6))
                raw = meter.get()
                if raw is not None:
                    reason = 'missing'
                    if metered:
                        prev = old.get('counters', {})
                        if 'used' not in old:
                            reason = 'baseline'
                        elif row['used'] > old['used']:
                            reason = 'increased'
                        elif any(v < prev.get(k, 0) for k, v in raw.items()):
                            reason = 'below_peak'
                        else:
                            reason = 'flat'
                    history = row['meter_stats'] = {d: v for d, v in old.get('meter_stats', {}).items() if start <= d <= str(day)}
                    counts = history[str(day)] = dict(history.get(str(day), {}))
                    counts[reason] = counts.get(reason, 0) + 1
                if not metered:
                    continue
                row['meter_at'] = now
                daily = row['daily'] = {d: n for d, n in old.get('daily', {}).items() if start <= d <= str(day)}
                # Baseline on first sample or after a long gap across midnight.
                if 'used' in old and before <= now and (
                        now - before <= 1200000 or datetime.date.fromtimestamp(before / 1000) == day):
                    delta = max(0, row['used'] - old['used'])
                    daily[str(day)] = round(daily.get(str(day), 0) + delta, 6)
            super()._save(accounts, options)

        def by_day(self, docs, providers):
            rows = self.accounts
            result = {}
            for doc in docs:
                cid = doc.channel_id
                if providers.get(cid, {}).get('unit') != 'credits':
                    continue
                for date, amount in rows.get(account_key(doc), {}).get('daily', {}).items():
                    totals = result.setdefault(date, {})
                    totals[cid] = round(totals.get(cid, 0) + amount, 6)
            return result

    return DailyBook()


def account_name(doc):
    name = str(doc.nickname or '').strip()
    if not name or name == str(doc.uid) or (doc.channel_id == 'trae' and name == 'TRAE 用户 ' + str(doc.uid)[-4:]):
        return '未命名账号'
    return name[:80]


class TraeTask:
    # The locked scheduler keys reservations, retries and history by uid alone.
    # Namespace only its bookkeeping; the client receives the unmodified document.
    channel_id = 'trae'

    def __init__(self, doc):
        self.doc = doc
        self.uid = 'trae:' + str(doc.uid)

    def label(self):
        return 'TRAE · ' + account_name(self.doc)


# Upstream checkin is a catalog hint, not permission to run desktop flows.
# Only adapters usable with the guest's interactive authorization are executable.
_CREDIT_TASKS = {'buddy': lambda d: d, 'trae': TraeTask}


def credit_channels():
    from wbspy.channels import CHANNELS
    return [cid for cid, ch in CHANNELS.items()
            if cid in _CREDIT_TASKS and 'chat' in ch.capabilities and 'checkin' in ch.capabilities]


def credit_accounts(docs):
    channels = credit_channels()
    return [_CREDIT_TASKS[d.channel_id](d) for d in docs
            if d.channel_id in channels
            and d.api_ready and 'checkin' in d.capabilities
            and not d.raw.get('traeReauth')]


def install_credit_tasks(api):
    # Use the same exclusive lock, day reservation and retry limits for both channels.
    once, sweep = api.run_once, api.checkin_sweep

    def run(doc, log):
        if not isinstance(doc, TraeTask):
            return once(doc, log)
        from wbspy.benefits import TraeCheckin
        if not doc.doc.api_ready or doc.doc.raw.get('traeReauth'):
            return {'checkin': '失败：需重新授权'}
        return TraeCheckin(doc.doc, log=log).run()

    def reconcile(docs, log):
        buddy = [d for d in docs if d.channel_id == 'buddy']
        out = sweep(buddy, log) if buddy else {}
        updates = {}
        for d in docs:
            if isinstance(d, TraeTask) and d.uid not in out:
                try:
                    result = run(d, log)
                except Exception:
                    result = {'checkin': '失败：签到异常'}
                out[d.uid] = result['checkin']
                if out[d.uid] not in ('今日已签', '未开放签到活动'):
                    updates[d.uid] = result
        # Periodic sweeps bypass _run_locked; retries already have a history entry.
        if updates and isinstance(getattr(log, '__self__', None), Credits):
            api._append_history(updates, [], docs, 'scheduled')
        return out

    api._eligible = credit_accounts
    api.run_once = run
    api.checkin_sweep = reconcile


def checkin_detail(text):
    if text in ('失败：需重新授权', '失败：签到异常'):
        return text
    if text == '失败：未确认本次领取':
        return '失败：旧记录未确认领取，未记录阶段'
    match = re.fullmatch(r'失败：([^ ]+) · ([^（]+)(?:（HTTP ([1-5][0-9]{2})）)?', text)
    if match and match[1] in _CHECK_STEPS:
        reason = match[2]
        if reason in _CHECK_REASONS:
            return text
        code = reason.partition(' · 业务码 ')[2]
        if re.fullmatch(_CHECK_CODE, code) and reason == check_rejection(code):
            return text
    return '失败'


class Credits:
    """One scheduler per guest. Never expose upstream logs, exceptions or raw payloads."""
    def __init__(self):
        from wbspy import automation, store
        install_credit_tasks(automation)
        self.api = automation
        self.store = store
        self.worker = self.manual = None
        self.stop = threading.Event()
        self.next_at = self.notice = ''
        self.saved = None
        self.history = []

    def alive(self):
        return self.worker is not None and self.worker.is_alive()

    def busy(self):
        return self.api.running() or (self.manual is not None and self.manual.is_alive())

    def report(self, line):
        import re
        next_at = re.fullmatch(r'(?:自动补签：下次检查 |轮询签到：下一轮 )(\d\d-\d\d \d\d:\d\d)', line)
        if next_at:
            self.next_at = next_at[1]
        if line.startswith('轮询异常：'):
            self.notice = '轮询异常，等待复查'

    def poll(self, stop, cold):
        # The upstream interval loop dispatches immediately, then waits. For a
        # warm service restart wait first, without postponing pending retries.
        if not cold:
            try:
                now = time.time()
                due = now + self.api._poll_cfg()['interval_minutes'] * 60
                _, day = self.api._load_day(self.api._day())
                if day.get('pending') and day.get('retry_at'):
                    due = min(due, day['retry_at'])
                self.next_at = time.strftime('%m-%d %H:%M', time.localtime(due))
                if stop.wait(max(0, due - now)):
                    return
            except Exception:
                self.notice = '读取轮询时间失败，等待复查'
                if stop.wait(60):
                    return
        self.api.poll_worker(self.report, stop)

    def restart(self, cold=False):
        self.stop.set()
        if self.alive():
            self.worker.join(2)
        if self.alive():
            raise RuntimeError('busy')
        self.next_at = self.notice = ''
        if self.store.load_config()['automation']['enabled']:
            self.stop = threading.Event()
            self.worker = threading.Thread(target=self.poll, args=(self.stop, cold), daemon=True)
            self.worker.start()

    def run(self, docs):
        try:
            self.api.run_all(docs, lambda _: None, source='manual')
        except self.api.AutomationBusy:
            self.notice = '已有任务正在运行'
        except Exception:
            self.notice = '本轮未完成'

    def action(self, op, value):
        if self.busy():
            raise ValueError('busy')
        if op == 'credits_run':
            docs = self.api._eligible(self.store.load_accounts())
            if not docs:
                raise ValueError('empty')
            self.notice = ''
            self.manual = threading.Thread(target=self.run, args=(docs,), daemon=True)
            self.manual.start()
            return
        cfg = self.store.load_config()
        auto = cfg['automation']
        if op == 'credits_enabled' and value in ('true', 'false'):
            auto['enabled'] = value == 'true'
        elif op == 'credits_interval' and 5 <= int(value) <= 1440:
            auto.update(mode='interval', interval_minutes=int(value))
        elif op != 'credits_restart' or not auto['enabled']:
            raise ValueError('setting')
        self.store.save_config(cfg)
        self.restart()

    def recent(self):
        path = self.api.HISTORY_PATH
        if not path.exists():
            return []
        stamp = path.stat().st_mtime_ns
        if stamp != self.saved:
            rows = []
            for run in json.loads(path.read_text(encoding='utf-8'))[:12]:
                label = {'scheduled': '自动', 'manual': '手动', 'retry': '自动补签'}.get(run.get('source'), '其他')
                at = datetime.datetime.fromtimestamp(run['at'] / 1000).strftime('%m-%d %H:%M')
                for account in run['results'][:32]:
                    summary = account['summary']
                    result = []
                    for key, name in [('checkin', '签到'), ('travel', '猫猫旅行'), ('tasks', '成长任务'),
                                      ('streak', '连续签到'), ('lottery', '抽奖'), ('makeup', '补签')]:
                        if key in summary:
                            text = str(summary[key])
                            if key == 'checkin' and text.startswith('失败') and str(account.get('uid', '')).startswith('trae:'):
                                result.append(name + checkin_detail(text))
                            else:
                                result.append(name + ('失败' if text.startswith('失败') else '：' + text[:48]))
                    if 'error' in summary:
                        result.append('执行异常')
                    title = str(account['label'])
                    if not title.startswith('TRAE · '):
                        title = 'WorkBuddy · ' + title.split('（国内版, ', 1)[0]
                    rows.append(dict(title=f'{at} · {label} · {title[:60]}',
                                     detail='\n'.join(result) or '暂无任务结果'))
            self.history = rows[:48]
            self.saved = stamp
        return self.history

    def snapshot(self, docs):
        auto = self.store.load_config()['automation']
        try:
            history = self.recent()
        except Exception:
            history = []
            self.notice = '记录读取失败'
        eligible = credit_accounts(docs)
        counts = collections.Counter(d.channel_id for d in eligible)
        checkins = {cid: counts[cid] for cid in credit_channels()}
        return dict(enabled=bool(auto['enabled']), alive=self.alive(), running=self.busy(),
                    count=len(eligible), checkins=checkins,
                    next=self.next_at, notice=self.notice,
                    zone=time.strftime('%Z'), history=history, interval_minutes=self.api._poll_cfg()['interval_minutes'])
