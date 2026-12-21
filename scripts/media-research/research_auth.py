"""Select a single in-memory test configuration before creating any subprocess.

No inference from the model or route. The emulator still verifies the exact
base address against its pinned digest before contacting the authorized server.
"""


def select_config(raw, slot, live, route):
    if not live:
        return ''

    def reject():
        raise SystemExit('Invalid temporary configuration; batch stopped')

    if slot not in ('single', 'first', 'second') or route not in ('chat', 'native', 'paired'):
        reject()
    if slot != 'single' and route == 'paired':
        reject()  # Separate trials must specify their own reader and slot.
    rows = [s.strip() for s in raw.splitlines() if s.strip()]
    if not rows or not rows[0].startswith('https://') or not rows[0].isprintable():
        reject()
    base, keys = rows[0], rows[1:]
    # Accept a repeated identical base but never infer a second destination.
    if len(keys) == 3 and keys[1] == base:
        keys = [keys[0], keys[2]]
    if len(keys) != (1 if slot == 'single' else 2) or len(set(keys)) != len(keys):
        reject()
    if any(not 12 <= len(key) <= 256 or '://' in key or
           not all('!' <= char <= '~' for char in key) for key in keys):
        reject()
    return base + '\n' + keys[1 if slot == 'second' else 0]


if __name__ == '__main__':
    # Synthetic placeholders only. Run in the no-credential renderer step.
    url = 'https://example.invalid/v1'
    a, b = 'A' * 16, 'B' * 16
    one = url + '\n' + a
    two = one + '\n' + b
    assert select_config(one, 'single', True, 'paired') == one
    assert select_config(two, 'second', False, 'chat') == ''
    for mode in ('chat', 'native'):
        for raw in (two, two.replace('\n', '\r\n'), one + '\n\n' + url + '\n' + b + '\n'):
            assert select_config(raw, 'first', True, mode) == one
            assert select_config(raw, 'second', True, mode) == url + '\n' + b
    for raw, slot, mode in [
        ('', 'single', 'chat'), (two, 'single', 'chat'), (one, 'first', 'native'),
        (one, 'second', 'chat'), (two, 'second', 'paired'), (two, 'first', 'renderer'),
        (two, 'other', 'chat'), (one + '\n' + a, 'second', 'chat'),
        (one + '\nhttps://different.invalid/v1\n' + b, 'second', 'chat'),
        (one + '\n' + url, 'second', 'chat'), (one + '\n' + b + ' label', 'second', 'chat'),
        (one + '\nshort', 'second', 'chat'), (two + '\n' + 'C' * 16, 'second', 'chat'),
    ]:
        try:
            select_config(raw, slot, True, mode)
        except SystemExit as error:
            assert str(error) == 'Invalid temporary configuration; batch stopped'
        else:
            raise AssertionError('Ambiguous configuration accepted')
    print('research credential selection guard: passed')
