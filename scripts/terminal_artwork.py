"""Regenerate the packaged terminal artwork with librsvg and cairo (Linux)."""
from pathlib import Path
from ctypes import CDLL, c_void_p, c_int, c_char_p, c_size_t

RES = Path(__file__).resolve().parents[1] / 'app/src/main/res'
# Stable launcher slot names used by installations predating the terminal artwork.
keys = 'f27a1a 7b61ff f26d9a 3ddc84 f5c542 2491ff f6f7f9 1c1c1e'.split()
first = ['f6f7f9_2491ff', '1c1c1e_2491ff']
slots = first + [a+'_'+b for a in keys for b in keys if a+'_'+b not in first]
palettes = ['F2F0FF 795BDB 242039 B69AFF', 'E5F4FF 247BC8 10263F 79C8FF',
            'E1F7F0 148776 102F30 6CE2BE', 'FFF0D8 CE761E 372516 FFC273',
            'FFE9F0 D95886 392131 FF9DBB', 'F1F2F5 484C59 1C1D22 E3E4EC']


def blend(a, b, amount):
    return ''.join('%02x' % int(int(a[i:i+2], 16)*(1-amount) + int(b[i:i+2], 16)*amount+.5)
                   for i in (0, 2, 4))


def art(index, transparent=False, adaptive=False):
    design, night = divmod(index, 2)
    style = design//6 if design < 18 else {30: 1, 31: 2}.get(design, 0)
    bg, accent = palettes[design % 6].split()[night*2:night*2+2]
    white, black = 'ffffff', '121026'
    front = blend('27253b' if night else white, accent, .16 if night else .05)
    ink = blend(accent, white if night else black, .64 if night else .41)
    shadow = '090722' if night else blend(accent, black, .4)
    border = blend(accent,black if night else white,.42 if night else .70)
    svg = '<defs>'
    for name, a, b in [('bg',blend(bg,white,.05 if night else .53),blend(bg,accent,.065 if night else .18)),
                       ('rear',blend(accent,white,.34),blend(accent,black,.15)),
                       ('window',blend(front,white,.09) if night else white,blend(front,black,.21) if night else blend(front,accent,.1))]:
        svg += f'<linearGradient id="{name}" x1="0.1" y1="0" x2="0.9" y2="1"><stop stop-color="#{a}"/><stop offset="1" stop-color="#{b}"/></linearGradient>'
    svg += '</defs>'
    if not transparent:
        svg += '<rect width="200" height="200" rx="46" fill="url(#bg)"/>'
    compact = 18 <= design < 24
    scale = .72 if adaptive else .86 if compact else .9 if design >= 30 else 1
    svg += f'<g transform="translate(100 100) scale({scale}) translate(-100 -100)">'
    if style == 0:
        angle = 18 if compact else 12
        svg += f'<rect x="35" y="49" width="119" height="93" rx="19" fill="url(#rear)" transform="rotate(-{angle} 94 94)"/>'
        for y,h,alpha in [(70,95,.045),(69,93,.075),(68,91,.09)]:
            svg += f'<rect x="47" y="{y}" width="124" height="{h}" rx="20" fill="#{shadow}" opacity="{alpha}"/>'
        svg += f'<rect x="47" y="66" width="124" height="91" rx="19" fill="url(#window)" stroke="#{border}" stroke-width="1.7"/>'
        if design < 24:
            svg += f'<g fill="#{accent}" opacity=".72"><circle cx="65" cy="82" r="3.1"/><circle cx="76" cy="82" r="3.1"/><circle cx="87" cy="82" r="3.1"/></g>'
        svg += f'<g transform="translate(0 {0 if design < 24 else -7})"><path d="M80 104 96 118 80 132" stroke="#{ink}" stroke-width="8.2"/><path d="M111 132h26" stroke="#{accent}" stroke-width="8.2"/></g>'
    elif style == 1:
        svg += f'<path d="M53 68 87 100 53 132" stroke="#{ink}" stroke-width="16"/><path d="M105 132h44" stroke="#{accent}" stroke-width="16"/>'
    else:
        svg += f'<rect x="33" y="46" width="134" height="108" rx="23" stroke="#{accent}" stroke-width="8"/><path d="M35 76H165" stroke="#{accent}" stroke-width="5"/><g fill="#{accent}"><circle cx="54" cy="62" r="3.5"/><circle cx="66" cy="62" r="3.5"/><circle cx="78" cy="62" r="3.5"/></g><path d="M68 100 85 115 68 130" stroke="#{ink}" stroke-width="8"/><path d="M103 130h29" stroke="#{accent}" stroke-width="8"/>'
    return svg+'</g>'


def render():
    r, c = CDLL('librsvg-2.so.2'), CDLL('libcairo.so.2')
    def bind(lib, name, result, *args):
        fn = getattr(lib,name)
        fn.restype, fn.argtypes = result, args
        return fn
    p, i, s = c_void_p, c_int, c_char_p
    read = bind(r,'rsvg_handle_new_from_data',p,s,c_size_t,p)
    draw = bind(r,'rsvg_handle_render_cairo',i,p,p)
    create = bind(c,'cairo_image_surface_create',p,i,i,i)
    context = bind(c,'cairo_create',p,p)
    write = bind(c,'cairo_surface_write_to_png',i,p,s)
    def png(path, size, body):
        data = f'<svg xmlns="http://www.w3.org/2000/svg" width="{size}" height="{size}" viewBox="0 0 200 200" fill="none" stroke-linecap="round" stroke-linejoin="round">{body}</svg>'.encode()
        handle = read(data,len(data),None)
        surface = create(0,size,size)
        ctx = context(surface)
        if not handle or not draw(handle,ctx) or write(surface,str(RES/path).encode()):
            raise ValueError(path)
        bind(c,'cairo_destroy',None,p)(ctx)
        bind(c,'cairo_surface_destroy',None,p)(surface)
        bind(r,'g_object_unref',None,p)(handle)
    for n, suffix in enumerate(slots):
        png(f'drawable-nodpi/ic_daiyu_launcher_{suffix}.png',256,art(n))
        png(f'drawable-nodpi/ic_terminal_mark_{suffix}.png',320,art(n,True))
    png('drawable-nodpi/ic_terminal_mark.png',320,art(0,True))
    for density, factor in zip(['mdpi','hdpi','xhdpi','xxhdpi','xxxhdpi'],[1,1.5,2,3,4]):
        png(f'drawable-{density}/ic_daiyu_foreground.png',int(108*factor),art(0,True,True))
        for suffix in ('','_round'):
            png(f'mipmap-{density}/ic_daiyu{suffix}.png',int(48*factor),art(0))


if __name__ == '__main__':
    render()
