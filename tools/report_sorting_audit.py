"""Build a local, anonymized report from UserTreeSortingAuditTest output."""
import collections
import hashlib
import html
import json
import sys
from pathlib import Path
import xml.etree.ElementTree as ET
from PIL import Image, ImageDraw, ImageFont

REPO = Path(__file__).resolve().parents[2]
DATA = REPO / 'app/app/build/sorting-audit'
OUT = REPO / 'work/sorting-audit'
OUT.mkdir(parents=True, exist_ok=True)
rows = json.loads((DATA / 'results.json').read_text(encoding='utf-8'))
inputs = json.loads((OUT / 'inputs.json').read_text(encoding='utf-8-sig'))
font = ImageFont.truetype('C:/Windows/Fonts/arial.ttf', 20)
small = ImageFont.truetype('C:/Windows/Fonts/arial.ttf', 13)


def load(name):
    return json.loads((DATA / (name + '.json')).read_text(encoding='utf-8'))


def relative_changes(first, second, ids=None):
    a = {p['id']: p for p in first['people']}
    b = {p['id']: p for p in second['people']}
    root = first['rootId']
    dx, dy = b[root]['x'] - a[root]['x'], b[root]['y'] - a[root]['y']
    return sum(abs(b[k]['x'] - a[k]['x'] - dx) > .5 or
               abs(b[k]['y'] - a[k]['y'] - dy) > .5 for k in (ids or a))


def routed_card_hits(data):
    hits = []
    for ri, route in enumerate(data['routes']):
        own = set(route['parents'] + route['children'])
        for p in data['people']:
            if p['id'] in own:
                continue
            x, y = p['x'], p['y']
            for a, b, c, d in route['segments']:
                if ((a == c and x < a < x + 280 and max(min(b, d), y) < min(max(b, d), y + 160)) or
                    (b == d and y < b < y + 160 and max(min(a, c), x) < min(max(a, c), x + 280))):
                    hits.append({'route': ri, 'card': p['id']})
                    break
    return hits


def panel(draw, data, box, title, labels, highlight=(), bounds=None):
    x0, y0, x1, y1 = box
    draw.text((x0, y0), title, font=font, fill='#172d39')
    people = data['people']
    if bounds is None:
        bounds = (min(p['x'] for p in people)-100, min(p['y'] for p in people)-100,
                  max(p['x'] for p in people)+380, max(p['y'] for p in people)+260)
    l, t, r, b = bounds
    scale = min((x1-x0)/(r-l), (y1-y0-45)/(b-t))
    def point(x, y): return x0+(x-l)*scale, y0+40+(y-t)*scale
    for route in data['routes']:
        for xa, ya, xb, yb in route['segments']:
            if max(xa,xb)<l or min(xa,xb)>r or max(ya,yb)<t or min(ya,yb)>b:
                continue
            xa, xb = max(l,min(r,xa)), max(l,min(r,xb))
            ya, yb = max(t,min(b,ya)), max(t,min(b,yb))
            draw.line([point(xa,ya),point(xb,yb)],fill='#9eb5c2',width=1)
    for p in people:
        if p['x']+280 < l or p['x'] > r or p['y']+160 < t or p['y'] > b:
            continue
        a = point(p['x'],p['y']); z = point(p['x']+280,p['y']+160)
        color = highlight.get(p['id'], '#deebef') if isinstance(highlight, dict) else (
            '#ffba76' if p['id'] in highlight else '#deebef')
        draw.rectangle([a,z], fill=color,outline='#526b7a')
        if scale > .2:
            draw.text(((a[0]+z[0])/2,(a[1]+z[1])/2),labels[p['id']],font=small,fill='#172d39',anchor='mm')


def report_after_fix():
    tree = load('4-arranged')
    people = {p['id']: p for p in tree['people']}
    red_parent = 'p_08b388da1f1848e399abcb6fd40bb0fc'
    junction = {'p_655e247b047e4e38a2369b7becaf20c6', 'p_0a23a132b5f449bc9cdad1149e0a7fdf'}
    purple = {'p_b2833c1cdad04c2f86faec20205079b5', 'p_487ccdd913aa40bca3605a0aef4e97a6'}
    fixed_junction = {'p_52f27969154e444cb139a6c49941a873', 'p_52885ac05a9547e3a4ea77404da28f1c'}
    lobe = junction | {'p_9b7ed2829ba74b1996475b19c8a0fd8c'}
    for route in tree['routes']:
        if 'p_0a23a132b5f449bc9cdad1149e0a7fdf' in route['children']:
            lobe.update(route['parents'] + route['children'])
    while True:
        size = len(lobe)
        for route in tree['routes']:
            if lobe.intersection(route['parents']):
                lobe.update(set(route['parents'] + route['children']) - fixed_junction)
        if size == len(lobe):
            break
    colors = dict.fromkeys(lobe, '#abdcc1')
    for route in tree['routes']:
        if red_parent in route['parents']:
            colors.update(dict.fromkeys(set(route['children']) - junction, '#f3a5a5'))
        if purple.intersection(route['parents']):
            colors.update(dict.fromkeys(route['children'], '#d7b4ee'))
    colors[red_parent] = '#f3a5a5'
    colors.update(dict.fromkeys(purple, '#d7b4ee'))
    colors.update(dict.fromkeys(fixed_junction, '#ffd487'))
    labels = {id: '' for id in people}
    baseline_file = OUT / 'tree-03-before-block-shift.json'
    baseline = json.loads(baseline_file.read_text(encoding='utf-8')) if baseline_file.is_file() else None
    shift_text = ''
    if baseline:
        old_people = {p['id']: p for p in baseline['people']}
        deltas = {(p['x'] - old_people[id]['x'], p['y'] - old_people[id]['y']) for id, p in people.items() if id in colors and id not in fixed_junction}
        if len(deltas) == 1:
            dx, dy = next(iter(deltas))
            if dx < 0 and dy == 0:
                shift_text = f' Вся обведённая область сдвинута влево на {-dx:g} px.'
        points = [p for version in [people, old_people] for id, p in version.items() if id in colors]
        bounds = (min(p['x'] for p in points) - 1600, min(p['y'] for p in points) - 180,
                  max(p['x'] for p in points) + 500, max(p['y'] for p in points) + 260)
        image = Image.new('RGB', (1600, 940), '#ffffff')
        draw = ImageDraw.Draw(image)
        panel(draw, baseline, (25, 20, 1575, 460), 'До сдвига выделенной области', labels, colors, bounds)
        panel(draw, tree, (25, 490, 1575, 930), 'После сдвига. Соседняя пара выделена жёлтым', labels, colors, bounds)
    else:
        image = Image.new('RGB', (1600, 450), '#ffffff')
        panel(ImageDraw.Draw(image), tree, (25, 20, 1575, 440), 'Дерево 03 после полной расстановки', labels, colors)
    image.save(OUT / 'tree-03-fixed.png')

    body = []
    for row in rows:
        before = row['before']
        after = row['after']
        values = [row['file'], row['people'], row['status'], row['reverseLinksMoved'], row['shuffledMoved'],
                  row['pinMoved'], before['tears'], after['tears'], after['crossings']]
        body.append('<tr>' + ''.join(f'<td>{html.escape(str(value))}</td>' for value in values) + '</tr>')
    marked = next(row['markedBranches'] for row in rows if 'markedBranches' in row)
    (OUT / 'after-fix.html').write_text(f'''<!doctype html><html lang="ru"><meta charset="utf-8">
<title>Деревья после исправления</title><style>
body{{font:16px/1.6 system-ui,sans-serif;max-width:1180px;margin:32px auto;padding:0 24px;color:#18323f}}
table{{border-collapse:collapse;width:100%;font-size:14px}}th,td{{padding:8px;border:1px solid #d5e0e5}}
th{{background:#e8f0f3}}img{{width:100%;border:1px solid #d5e0e5}}</style>
<h1>Расстановка после исправления</h1>
<p>В дереве 03 зазоры возле красной группы и между фиолетовыми ветками составляют
{marked['redGap']:g} и {marked['purpleGap']:g} px соответственно. До соседней пары остаётся {marked['junctionGap']:g} px.{shift_text}</p>
<img src="tree-03-fixed.png" alt="Дерево 03 с отмеченными красной, фиолетовой и зелёной группами">
<table><tr><th>Файл</th><th>Карточки</th><th>Результат</th><th>Сдвигов при развороте связей</th>
<th>Сдвигов при перемешивании</th><th>Сдвигов при закреплении корня</th><th>Вторжения в исходном файле</th>
<th>Вторжения после расстановки</th><th>Пересечения ортогональных маршрутов</th></tr>{''.join(body)}</table>
<p>Вторжение означает чужую карточку между детьми одной семьи. Одна карточка может учитываться в нескольких группах.</p>
<p>В крупных и смешанных родственных графах часть вторжений остаётся. Таблица показывает их число отдельно от пересечений линий.</p>
<p><a href="report.html">Исходный аудит</a> · <a href="results-after-fix.json">Данные нового прогона</a></p></html>''',
        encoding='utf-8')
    (OUT / 'results-after-fix.json').write_text(json.dumps(rows, ensure_ascii=False, indent=2), encoding='utf-8')
    print(OUT / 'after-fix.html')


if '--after-fix' in sys.argv:
    report_after_fix()
    raise SystemExit


evidence = []
for i, row in enumerate(rows):
    arranged = load(f'{i}-arranged')
    row['reverseLinksRelativeMoved'] = relative_changes(arranged, load(f'{i}-reverse-links'))
    row['routedForeignCardHits'] = len(routed_card_hits(arranged))
    evidence.append({'file':row['file'], 'sha256':hashlib.sha256(Path(inputs[i]).read_bytes()).hexdigest(),
                     'reverseLinksRelativeMoved':row['reverseLinksRelativeMoved'],
                     'routedForeignCardHits':row['routedForeignCardHits']})

for i, lo, hi in [(2,200,201),(3,119,120)]:
    ids = [p['id'] for p in load(f'{i}-arranged')['people']]
    evidence[i]['thresholdRelativeMoved'] = relative_changes(load(f'{i}-size-{lo}'),load(f'{i}-size-{hi}'),ids)

base, pinned = load('4-arranged'), load('4-pinned')
labels = {p['id']:f'P{i+1}' for i,p in enumerate(base['people'])}
img = Image.new('RGB',(1800,850),'#ffffff'); draw = ImageDraw.Draw(img)
all_people = base['people'] + pinned['people']
shared_bounds = (min(p['x'] for p in all_people)-100,min(p['y'] for p in all_people)-100,
                 max(p['x'] for p in all_people)+380,max(p['y'] for p in all_people)+260)
panel(draw,base,(25,20,1775,400),'03: обычная расстановка — 0 вторжений в группы детей',labels,[base['rootId']],shared_bounds)
panel(draw,pinned,(25,435,1775,825),'03: закреплён корень в той же позиции — 38 вторжений',labels,[base['rootId']],shared_bounds)
img.save(OUT/'pin-regression.png')

aug = load('2-arranged'); by = {p['id']:p for p in aug['people']}
labels = {p['id']:f'P{i+1}' for i,p in enumerate(aug['people'])}
pair = ['p_mrc9eaa7_um39au','p_mrc9br2r_qdhikr']
selected = [by[k] for k in pair]
l = min(p['x'] for p in selected)-400; r = max(p['x'] for p in selected)+680
t = min(p['y'] for p in selected)-200; b = max(p['y'] for p in selected)+800
img = Image.new('RGB',(1500,430),'#ffffff'); draw = ImageDraw.Draw(img)
panel(draw,aug,(20,15,1480,415),'22 августа: между двумя партнёрами 3640 px вместо 40 px',labels,pair,(l,t,r,b))
img.save(OUT/'partner-gap.png')

suites = [ET.parse(p).getroot() for p in (REPO/'app/app/build/test-results/testDebugUnitTest').glob('TEST-*.xml')]
counts = {k:sum(int(s.get(k,0)) for s in suites) for k in ['tests','failures','errors','skipped']}
(OUT/'results.json').write_text(json.dumps(rows,ensure_ascii=False,indent=2),encoding='utf-8')
(OUT/'evidence.json').write_text(json.dumps({'tests':counts,'files':evidence},ensure_ascii=False,indent=2),encoding='utf-8')

table = ''.join('<tr>'+''.join(f'<td>{html.escape(str(v))}</td>' for v in [
    row['file'],row['people'],row['links'],row['status'],row['after']['tears'],
    len(row['after']['offCenterFamilies']),row['reverseLinksRelativeMoved']])+'</tr>' for row in rows)
boundary = ''.join(f"<tr><td>{html.escape(row['file'])}</td><td>{v['size']}</td><td>{v['metrics']['tears']}</td>"
                   f"<td>{v['metrics']['anchorError']}</td><td>{v['metrics']['detached']}</td></tr>"
                   for row in rows for v in row.get('boundaryChecks',[]))
hashes = ''.join(f"<tr><td>{html.escape(x['file'])}</td><td><code>{x['sha256']}</code></td></tr>" for x in evidence)
report = f'''<!doctype html><html lang="ru"><meta charset="utf-8"><title>Аудит расстановки деревьев — 6 декабря 2026</title>
<style>body{{font:16px/1.6 system-ui,sans-serif;max-width:1180px;margin:40px auto;padding:0 24px;color:#18323f;background:#f8fafb}}
h1,h2,h3{{line-height:1.25}}h2{{margin-top:42px}}table{{border-collapse:collapse;width:100%;font-size:14px;background:white}}
th,td{{padding:10px;border:1px solid #d5e0e5;text-align:left}}th{{background:#e8f0f3}}code{{font-size:12px;overflow-wrap:anywhere}}
img{{width:100%;border:1px solid #d5e0e5}}.note{{padding:16px;background:#e8f0f3}}.severity{{font-weight:700;color:#9e3b15}}</style>
<h1>Аудит сортировки и расстановки деревьев</h1><p>6 декабря 2026 · AndroidFT 2.8.3 · JVM / Java 17</p>
<p class="note">Воспроизведены дефекты качества расстановки. Потери данных при полной расстановке на этих пяти файлах не обнаружены.
Производственный код не изменён. Добавлен отдельный воспроизводимый аудит. Вложения прочитаны как данные.</p>
<h2>Проверенные файлы</h2><table><tr><th>Файл</th><th>Людей</th><th>Связей</th><th>Результат</th><th>Вторжения в семьи</th><th>Семьи со смещённым центром</th><th>Изменились относительно корня при развороте links</th></tr>{table}</table>
<p>Вторжение — чужая карточка между детьми одной семьи на той же строке, с исключением партнёров этих детей; одна карточка может учитываться в нескольких семьях.
Это метрика FamilyBandRepair, а не число пересечений карточек. Смещённый центр — отклонение центра родителей от середины крайних детей более чем на 20,5 px.
В сложных семьях само по себе такое отклонение допустимо и не считается отдельной ошибкой. Во всех пяти основных результатах жёстких нарушений LayoutConstraints нет.</p>
<h2>1. Закрепление сохраняет карточку, но отменяет исправление семейных групп</h2>
<p class="severity">Высокий приоритет · подтверждено на 03family-tree-2026-11-27.ftree</p>
<p>Выполнить arrangeFresh, закрепить корневую карточку без перемещения, повторить arrangeFresh. Результат APPLIED,
закрепление остаётся на месте, но 100 из 107 карточек меняют координаты; вторжения растут с 0 до 38,
суммарная ошибка семейных центров — с 9740 до 17920 px. Уже существующая раскладка удовлетворяет этому закреплению,
поэтому такая деградация не вызвана необходимостью сдвинуть корень.</p>
<p>Причина: TreeLayoutEngine.java:322–336 вызывает tryPlaceSecondaryPartners только при pins.isEmpty(). Исправление,
которое восстанавливает структуру дерева с дополнительным партнёром, полностью пропускается даже при одном совместимом закреплении.
Рекомендация: строить одну структурную кандидатуру с учётом дополнительных партнёров, затем привязывать её к закреплениям;
проверять сохранение семейных групп перед применением.</p><img src="pin-regression.png" alt="Сравнение расстановки до и после закрепления корня; имена заменены номерами">
<h2>2. Порядок записей связей влияет на геометрию</h2>
<p class="severity">Средний приоритет · подтверждено на всех пяти файлах</p>
<p>Разворот списка links без изменения самих связей и их side меняет абсолютные позиции 527, 527, 128, 65 и 65 карточек.
После исключения общего сдвига относительно корня изменения остаются у 526, 526, 126, 65 и 65 карточек.
Разворот порядка people отдельно меняет 105 карточек в августовском дереве; в остальных четырёх случаях этот вариант стабилен.</p>
<p>В buildRelations (TreeLayoutEngine.java:4789) используются LinkedHashSet и preferredSide с зависимым от обхода обновлением.
FamilyLayoutGraph.java:282–305 создаёт семейные группы в порядке родительских связей.
SiblingContourPacking.java:23–42 сортирует семьи только по строке: при равенстве сохраняется исходный порядок.
Последовательные улучшения поэтому не имеют единого канонического порядка при равных условиях.
Рекомендация: канонический порядок семей и разрешение конфликтов side, затем тесты эквивалентных перестановок входа.
Сам по себе повторный запуск на одном и том же порядке стабилен.</p>
<h2>3. Между двумя партнёрами остаётся разрыв в 91 клетку</h2>
<p class="severity">Высокий приоритет для читаемости · подтверждено на family-tree-2026-08-22.ftree</p>
<p>После успешной полной расстановки есть пара из отдельного домохозяйства ровно с двумя участниками,
между краями карточек которой 3640 px вместо обычных 40 px.
ID: <code>p_mrc9eaa7_um39au</code> и <code>p_mrc9br2r_qdhikr</code>.
Ещё две пары имеют разрывы 3440 и 680 px; они относятся к домохозяйствам с несколькими партнёрами,
где не любая пара обязана быть соседней. Суммарный unionSlack равен 7640 px, вторжения в группы детей — 17.</p>
<p>Причина принятия: LayoutConstraints.java:98–116 проверяет для партнёров вертикальный уровень,
но не горизонтальную целостность пары. arrangeFresh в конце принимает результат только по этому валидатору.
Рекомендация: отдельно проверять целостность обычной пары, а для нескольких союзов — связность и порядок всего домохозяйства;
при финальных перемещениях переносить такие блоки целиком.</p><img src="partner-gap.png" alt="Разрыв обычной пары; личные имена заменены номерами">
<h2>4. Несвязанные карточки переключают алгоритм существующей семьи</h2>
<p class="severity">Средний приоритет · подтверждено на обеих границах 120–200</p>
<p>В TreeLayoutEngine.java:199–216 блок GenerationGapCompaction / FamilyChildBandCompaction /
TerminalFamilyAlignment включён по общему state.people.size(), включая совершенно несвязанных людей.</p>
<table><tr><th>Исходный файл</th><th>Общее число карточек</th><th>Вторжения</th><th>Ошибка центров, px</th><th>Удаление родителей от диапазона детей, px</th></tr>{boundary}</table>
<p>В августовском дереве переход 200 → 201 меняет относительную геометрию 125 из 128 исходных людей;
в дереве 02 переход 119 → 120 меняет 9 из 106.
Переход 119 → 120 увеличивает ошибку центров с 8840 до 11680 px без изменения родства исходных людей.
Рекомендация: выбирать алгоритм по размеру и сложности связной компоненты, упаковывать компоненты после её расчёта;
исключить изолированные карточки из всех семейных проходов, а не только временно сдвигать их вниз.</p>
<h2>5. Успех проверки не гарантирует качество семейных групп</h2>
<p class="severity">Средний приоритет · пробел финальной приёмки результата</p>
<p>У Washington остаются 44 суммарных вторжения, у августовского дерева — 17, при этом статус APPLIED.
LayoutConstraints проверяет координаты, сетку, минимальный зазор, поколения и границы, но не структуру полос детей,
горизонтальную целостность союза или качество центрирования.
Проверка keepsDistinctOriginsTogether (SiblingContourPacking.java:67) покрывает лишь часть случаев двух разных семей происхождения,
поэтому не заменяет общую проверку целостности семьи.</p>
<p>Рекомендация: перед фиксацией результата проверять необходимые семейные инварианты и сравнивать качество подходящих кандидатов.
Не превращать каждое отклонение центра в жёсткую ошибку: в сложном родстве нужны явно описанные компромиссы.</p>
<h2>6. Метрика пересечений не соответствует рисуемым маршрутам</h2>
<p>LayoutScorer.java:287–321 считает пересечения прямых от родителя к ребёнку, а FamilyLineRouter строит ортогональные маршруты
с общим семейным стволом и шиной. Значения lineCrossings (например, 1609 для Washington) нельзя выдавать за фактические
пересечения линий на экране. Полная производственная расстановка сейчас не вызывает SmartLayoutSolver / LayoutScorer;
это недоработка диагностики и кандидатного решателя, а не доказанная причина основной геометрии.
Независимая проверка настоящих ортогональных сегментов не нашла проходов через внутреннюю область чужих карточек
ни на одном из пяти основных результатов. Пересечения линий друг с другом отдельно не подсчитывались.</p>
<h2>7. Старый локальный метод требует отдельной защиты</h2>
<p>Прямой вызов layoutAfterAddition на августовском графе после добавления ребёнка/сиблинга нарушает уровни поколений
и выводит часть карточек за границы; добавление партнёра в трёх небольших деревьях оставляет пересечения карточек.
Это библиотечные пробы с явно заданной начальной позицией нового человека. Они не воспроизводят целиком пользовательский сценарий.
Важное ограничение: MainActivity.java:3779 запускает startManualArrange(true), то есть полную расстановку;
все 15 проверок этого действующего пути получили APPLIED без жёстких нарушений.
Локальный метод используется внутри пошагового восстановления с другим флагом rebuildStep; переносить на него выводы прямого вызова нельзя.</p>
<h2>Тестирование и ограничения</h2>
<p>Итог: {counts['tests']} JUnit-тестов, {counts['failures']} падений, {counts['errors']} ошибок, {counts['skipped']} пропусков.
Из них 127 существующих тестов и один новый сценарный аудит с несколькими проверками внутри.</p>
<ul><li>Пять исходных файлов: полная расстановка, повтор, старт из кучи, перестановка links и people,
закреплённый корень, отмена на промежуточном этапе.</li>
<li>Во всех пяти случаях сохранены содержимое карточек, связи, альбомы, история и настройки, кроме разрешённых размеров поля;
отмена восстановила сериализуемое состояние.</li>
<li>60 выбранных семейных групп: вызовы rebuildSelected успешны, вне выделения карточки не сдвинулись,
жёстких нарушений геометрии не обнаружено.</li>
<li>15 проб действующей полной авторасстановки после добавления ребёнка, сиблинга и партнёра;
15 дополнительных прямых проб старого локального метода.</li>
<li>Пороговые проверки 119/120/121 и 199/200/201 с добавлением несвязанных карточек.</li></ul>
<p>Время основной расстановки на этой JVM: 0,09–2,16 секунды; порядок запуска и прогрев влияют на результат.
Это не измерение на Android-телефоне. Рендеринг устройства, взаимодействие с экраном и полный импорт медиа не тестировались.
Из .ftree читался tree.json штатным TreeStore.parse; GEDCOM — штатным parseGedcom.
Индекс codebase_memory недоступен: list_projects и index_status вернули Transport closed; выводы проверены по исходникам.</p>
<p>Положительные проверки не означают, что все найденные дефекты исправлены. Аудит намеренно записывает метрики качества,
а проверяет утверждениями базовые гарантии сохранности, повторяемости и отмены. Производственный алгоритм не менялся.</p>
<h2>Как повторить</h2><p>Новый тест: <code>app/app/src/test/java/ru/drshapaya/androidft2/UserTreeSortingAuditTest.java</code>.
Переменная ANDROIDFT_SORT_AUDIT_FILES указывает на UTF-8 JSON-массив пяти полных путей. Без этой переменной аудит пропускается,
поэтому тесты не зависят от частных файлов в Downloads.</p>
<pre>cd app
$env:ANDROIDFT_SORT_AUDIT_FILES = 'D:/DS/Work/Projects/AndroidFT/work/sorting-audit/inputs.json'
.\\gradlew.bat :app:testDebugUnitTest --offline --tests '*UserTreeSortingAuditTest' --console=plain
cd ..
python app/tools/report_sorting_audit.py</pre>
<p>Сырые результаты: <a href="results.json">results.json</a>; контрольные суммы и итог тестов: <a href="evidence.json">evidence.json</a>.
Координаты и реальные маршруты отдельных сценариев сохранены в <code>app/app/build/sorting-audit/</code>.
Рисунки выше используют анонимные номера карточек.</p>
<h2>Контрольные суммы исходных файлов</h2><table><tr><th>Файл</th><th>SHA-256</th></tr>{hashes}</table>
</html>'''
(OUT/'report.html').write_text(report,encoding='utf-8')
print(OUT/'report.html')
print(json.dumps(counts))
