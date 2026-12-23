"""Public domain-style original stories for demonstrating reader features. No user books."""
import io
import re
from dataclasses import dataclass
from math import cos, pi, sin
from pathlib import Path

from PIL import Image, ImageDraw
from reader_samples import make_book


@dataclass(frozen=True)
class Subject:
    key: str
    pattern: str
    title: str
    caption: str
    scene: str = 'reader'


# Descriptions label the demonstration, not the outcome of a regression test.
SUBJECTS = (
    Subject('float', r'浮动|绕排|环绕|float\b', '图文绕排', '插图旁的文字与图下的通栏正文'),
    Subject('profile', r'表格|人物卡|人物档案|跨行|跨列|table\b', '人物档案', '带有合并单元格的资料表'),
    Subject('ruby', r'注音|振假名|ruby\b|假名', '字间注音', '汉字上方的读音与中日文混排'),
    Subject('verse', r'段距|留白|间距|行高|行距|换行|诗节|缩进|内边距', '段落留白', '诗节内的换行与段落之间的留白'),
    Subject('footnote', r'脚注|注释|noteref', '书内脚注', '点按正文注号查看释义'),
    Subject('toc', r'目录|列表|编号|链接', '章节目录', '多级编号与书内链接'),
    Subject('art', r'插图|彩插|图片|SVG\b|图版', '卷首插画', '按原图比例排入正文的插画'),
    Subject('library', r'书架|分组|书签|缓存', '书架设置', '书架与书籍管理选项', 'library'),
    Subject('sources', r'书源|搜索', '书源设置', '书源与搜索选项', 'sources'),
    Subject('backup', r'导入|导出|备份|同步|WebDAV', '备份设置', '备份、恢复与同步选项', 'backup'),
    Subject('appearance', r'主题|配色|外观|日夜|背景', '外观设置', '主题与界面选项', 'appearance'),
    Subject('reading', r'翻页|朗读|听书|净化|阅读设置', '阅读设置', '阅读与翻页选项', 'reading'),
)
DEFAULT = Subject('reader', '', '正文阅读', '沿江手记 · 夜航')


def select_subjects(notes):
    matches = [(match.start(), subject) for subject in SUBJECTS
               if (match := re.search(subject.pattern, notes, re.I))]
    result = [s for _, s in sorted(matches, key=lambda pair: pair[0])]
    if not any(s.scene == 'reader' for s in result):
        result.append(DEFAULT)
    return result


def star_chart():
    """Simple geometric test plate. The colored edges make crop or distortion visible."""
    img = Image.new('RGB', (640, 800), '#133b48')
    draw = ImageDraw.Draw(img)
    draw.rectangle((16, 16, 623, 783), outline='#719799', width=2)
    for radius in (92, 172, 258):
        draw.ellipse((320-radius, 378-radius, 320+radius, 378+radius), outline='#447078', width=2)
    points = [(111, 354), (232, 302), (318, 429), (474, 232), (521, 357), (452, 495), (318, 429), (235, 566)]
    draw.line(points, fill='#7cc5be', width=4)
    for i, (x, y) in enumerate(points):
        radius = 38 if i == 2 else 19
        draw.polygon([(x + cos(a*pi/4)*radius*(.32 if a % 2 else 1),
                       y + sin(a*pi/4)*radius*(.32 if a % 2 else 1)) for a in range(8)], fill='#ffe0a8')
    draw.line((205, 706, 435, 706), fill='#e6b576', width=3)
    data = io.BytesIO()
    img.save(data, format='PNG')
    return data.getvalue()


NOTE_TEXT = '视星等是从观测位置测得的天体亮度等级，数值越小，天体越亮。'
INTRO = '岛上的灯塔熄灭以后，天文台成了海边最后一处亮着灯的地方。'
TEXT = ('每到夜晚，观星人就把望远镜搬上平台。海风吹过木窗，桌上的星图轻轻卷起一角。'
        '他用铅笔把散落的星点连起来，再把观测的时间写在页边。')
ENDING = '远处传来了一声汽笛。小船已经靠岸，岸上的人还在仰望星空。'


def sample_book(path: Path, key: str, nonce: str):
    bodies = {
        'float': ('海边的天文台', '<img src="sky.png" alt="星图" style="float:right;width:38%;margin:0 0 0.5em 1em"/>'
                  f'<p>{INTRO}</p><p>{TEXT}</p><p>{ENDING}</p>'),
        'profile': ('观星人手记', f'<p>{INTRO}</p><table style="width:100%">'
                    '<tr><td rowspan="2" style="background:#dcece6">档案</td><td>姓名</td><td>林远</td></tr>'
                    '<tr><td>驻地</td><td>北塔</td></tr><tr><td colspan="3">观测时刻　夜间九点</td></tr></table>'
                    f'<p>{TEXT}</p>'),
        'ruby': ('在星空下', '<p><ruby>星空<rt>ほしぞら</rt></ruby>の下で、'
                 '<ruby>光<rt>ひかり</rt></ruby>を見つけた。</p><p>我在星空下看见了一束光。</p>'
                 '<p>旅人把<ruby>海<rt>うみ</rt></ruby>、<ruby>風<rt>かぜ</rt></ruby>和'
                 '<ruby>月<rt>つき</rt></ruby>写在了同一页。每个字的上方，都有他亲手标下的读音。</p>'),
        'verse': ('潮汐', '<p>山风掠过天文台<br/>旧钟敲过第三声<br/>晨星淹没在天边</p>'
                  '<p>远处的船靠了岸<br/>海水漫过青石板<br/>留下银色的细沙</p>'
                  '<p style="padding:1em 0;text-align:center">※</p><p>天色渐亮，人们沿着堤岸往家走去。</p>'),
        'footnote': ('观星词典', '<p>观测者用视星等<a class="duokan-footnote" href="#light" style="color:#165ec2"><sup>①</sup></a>描述从地球上看到的星星有多亮。</p>'
                     '<p>看起来明亮的星，可能离我们更近，也可能本身就发出更强的光。</p>'
                     f'<ol class="duokan-footnote-content"><li class="duokan-footnote-item" id="light">{NOTE_TEXT}</li></ol>'),
        'toc': ('星图与潮汐', '<ol><li><a href="c1.xhtml">海边的天文台</a><ol><li>观星人</li><li>望远镜</li>'
                '</ol></li><li><a href="c2.xhtml">夜航</a></li><li>潮汐</li></ol>'),
        'art': ('北方星图', '<p style="text-align:center">&#160;<img src="sky.png" alt="夜晚的星图" style="width:82%"/></p>'),
        'reader': ('夜航', f'<p>{INTRO}</p><p>{TEXT}</p><p>{ENDING}</p>'),
    }
    title, body = bodies[key]
    style = 'p{margin:0.7em 0;text-indent:0;line-height:1.6} td{border:1px solid #66918a;padding:0.35em} h2{margin:0 0 1em}'
    chapters = [(title, '<h2>' + title + '</h2>' + body)]
    if key == 'toc':
        chapters.extend([('海边的天文台', f'<p>{INTRO}</p>'), ('夜航', f'<p>{ENDING}</p>')])
    resources = {'sky.png': ('image/png', star_chart())} if key in {'float', 'art'} else {}
    return make_book(path, chapters, resources, nonce, css=style)
