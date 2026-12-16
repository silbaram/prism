import {basisLabel, change, exposureWindow, signed, calendar, color, comparisonOptions, count, percent, recentRange, timelineOptions} from './conversion-series.mjs';

const captions = {
    comparison: ['전체 기간 전환율'],
    interval: ['전체 기간'],
    daily: ['첫 노출일별 전환율', '첫 노출일 기준으로 이후의 전환도 반영합니다. 첫 노출이 없는 날은 선이 끊깁니다.'],
    cumulative: ['누적 고유 사용자', '실험 시작부터 날짜별로 누적합니다. 같은 사용자는 변형마다 한 번만 셉니다.']
};

function fillTable(table, {dates, variants}) {
    const headings = Array.from(table.tHead.rows[0].cells, cell => cell.textContent);
    const body = document.createElement('tbody');
    dates.forEach((day, index) => {
        for (const variant of variants) {
            const point = variant.values[index];
            const row = body.insertRow();
            [day, variant.variant, count(point.exposed), count(point.converted), percent(point.rate),
                count(point.cumulativeExposed), count(point.cumulativeConverted)].forEach((value, column) => {
                const cell = row.insertCell();
                cell.dataset.label = headings[column];
                cell.textContent = value;
            });
        }
    });
    table.tBodies[0].replaceWith(body);
}

function renderImpact(panel, rows, control, planned) {
    if (!control || rows.length < 2) return;
    const heading = document.createElement('h5');
    heading.textContent = basisLabel(control.variant, planned);
    panel.append(heading);
    rows.forEach((row, i) => {
        if (row === control) return;
        const result = document.createElement('div');
        result.style.setProperty('--variant-color', color(i));
        const name = document.createElement('strong');
        name.className = 'prism-variant-tag';
        name.textContent = row.variant;
        result.append(name);
        const delta = change(row.rate, control.rate);
        for (const [label, value] of [['전환율 차이', signed(delta.points, '%p')], ['상대 증감률', signed(delta.relative, '%')]]) {
            const field = document.createElement('span');
            const number = document.createElement('strong');
            number.textContent = value;
            field.append(label, number);
            result.append(field);
        }
        panel.append(result);
    });
    const foot = document.createElement('small');
    foot.textContent = control.rate == null ? '대조군 노출이 없어 비교할 수 없습니다.'
        : control.rate === 0 ? '대조군 전환율이 0%여서 상대 증감률을 계산할 수 없습니다.'
        : '관측값의 차이입니다. 통계적 유의성은 실험 검정에서 확인하세요.';
    panel.append(foot);
}

function setup(root, echarts) {
    const find = selector => root.querySelector(selector);
    const plot = find('.prism-chart-plot');
    const form = find('form');
    const period = find('.prism-chart-period');
    const dates = find('.prism-date-toggle');
    const metric = find('select');
    const status = find('[role=status]');
    const retry = find('[data-retry]');
    const details = find('details');
    const legend = find('.prism-chart-legend');
    const fit = find('[data-fit]');
    const visiblePeriod = find('.prism-visible-period');
    const impact = find('.prism-impact');
    const buttons = root.querySelectorAll('[data-view]');
    const rows = Array.from(root.closest('section').querySelectorAll('tr[data-exposed]'), (row, i) => {
        const {exposed, converted, rate, lower, upper} = row.dataset;
        const name = row.querySelector('th');
        row.style.setProperty('--variant-color', color(i));
        return {variant: name.textContent, control: row.dataset.control === 'true', exposed: Number(exposed), converted: Number(converted),
            rate: rate == null ? null : Number(rate), lower: lower == null ? null : Number(lower), upper: upper == null ? null : Number(upper)};
    });
    let view = 'comparison', history, range, request;
    renderImpact(impact, rows, rows.find(row => row.control), root.dataset.planned === 'true');
    let chart, updated = false, autoFit = true, zoom = null;
    const isTimeline = () => view === 'daily' || view === 'cumulative';
    let renderedRange;
    function updateTable() {
        if (!details.open || details.hidden || !range || range === renderedRange) return;
        fillTable(find('table'), range);
        renderedRange = range;
    }

    const selection = new Map(rows.map(row => [row.variant, true]));
    function updateLegend() {
        const first = zoom?.startValue ?? 0;
        const last = zoom?.endValue ?? range.dates.length - 1;
        const day = i => range.dates[i].replaceAll('-', '.');
        const label = first === last ? day(first) : day(first) + ' – ' + day(last);
        visiblePeriod.textContent = view === 'cumulative' ? day(last) + ' 기준'
            : zoom ? '표시 ' + label : '';
        fit.hidden = view !== 'daily';
        fit.setAttribute('aria-pressed', String(autoFit));
        const onlyOne = [...selection.values()].filter(Boolean).length === 1;
        for (const [i, button] of Array.from(legend.children).entries()) {
            const variant = range.variants[i];
            const visible = selection.get(variant.variant);
            button.lastElementChild.textContent = view === 'cumulative' ? count(variant.values[last][metric.value]) + '명' : '';
            button.setAttribute('aria-pressed', String(visible));
            button.setAttribute('aria-disabled', String(visible && onlyOne));
        }
        const empty = view === 'daily' && !range.variants.some(v =>
            selection.get(v.variant) && v.values.slice(first, last + 1).some(p => p.exposed));
        message(empty ? '표시 중인 변형에 이 기간 동안 처음 노출된 사용자가 없습니다.' : '');
    }

    rows.forEach(({variant}, i) => {
        const button = document.createElement('button');
        button.type = 'button';
        button.style.setProperty('--variant-color', color(i));
        button.append(variant, document.createElement('strong'));
        button.addEventListener('click', () => {
            if (button.getAttribute('aria-disabled') === 'true') return;
            selection.set(variant, !selection.get(variant));
            if (view === 'daily' && autoFit) return draw();
            updateLegend();
            chart.dispatchAction({type: 'legendToggleSelect', name: variant});
        });
        legend.append(button);
    });

    function message(text, canRetry = false) {
        status.textContent = text;
        status.hidden = !text;
        retry.hidden = !canRetry;
    }

    function draw() {
        const timeline = isTimeline();
        plot.hidden = timeline && !range;
        details.hidden = !timeline || !range;
        period.hidden = !timeline || !range;
        find('.prism-series-tools').hidden = !timeline || !range;
        impact.hidden = view !== 'comparison' || !impact.childElementCount;
        find('.prism-chart-update').hidden = !timeline || !updated;
        metric.hidden = view !== 'cumulative';
        const [title, hint = ''] = captions[view];
        find('[data-chart-title]').textContent = title;
        find('.prism-interval-key').hidden = view !== 'interval';
        find('[data-chart-hint]').hidden = !hint;
        find('[data-chart-hint]').textContent = hint;
        if (plot.hidden) {
            if (request) message('일별 기록을 집계하고 있습니다.');
            return;
        }
        const height = view === 'interval' ? rows.length * 94 + 40 : Math.max(146, rows.length * 48 + 48);
        plot.style.height = (timeline ? 266 : height) + 'px';
        if (!chart) {
            chart = echarts.init(plot, null, {renderer: 'svg'});
            chart.on('datazoom', () => {
                if (!isTimeline() || !range) return;
                const {startValue, endValue} = chart.getOption().dataZoom[0];
                if (!autoFit && zoom?.startValue === startValue && zoom.endValue === endValue) return;
                autoFit = false;
                zoom = {startValue, endValue};
                updateLegend();
            });
        } else chart.resize();
        const selected = Object.fromEntries(selection);
        // Automatic fitting belongs to daily CVR. Manual slider positions span both timelines.
        if (autoFit) {
            zoom = view === 'daily' ? exposureWindow(range, selected) : null;
            if (zoom && zoom.startValue === 0 && zoom.endValue === range.dates.length - 1) zoom = null;
        }
        const options = timeline
            ? timelineOptions(range, view === 'daily' ? 'rate' : metric.value, selected, zoom, plot.clientWidth)
            : comparisonOptions(rows, view === 'interval', plot.clientWidth < 480);
        chart.setOption(options, {notMerge: true});
        updateTable();
        if (timeline) {
            updateLegend();
        } else if (rows.some(row => !row.exposed)) {
            message('노출이 없는 변형에는 값이 표시되지 않습니다.');
        } else {
            message('');
        }
    }

    function toggleDates(open) {
        form.hidden = !open;
        dates.setAttribute('aria-expanded', String(open));
        if (open) form.elements.from.focus();
    }

    dates.addEventListener('click', () => toggleDates(form.hidden));

    function applyRange(from, to, fitData = false) {
        try {
            range = calendar(history, from, to);
        } catch (error) {
            if (!(error instanceof RangeError)) throw error;
            form.elements.to.setCustomValidity(error.message);
            form.reportValidity();
            return;
        }
        autoFit = fitData;
        zoom = null;
        form.elements.from.value = from;
        form.elements.to.value = to;
        form.elements.to.setCustomValidity('');
        const finalDate = from.slice(0, 4) === to.slice(0, 4) ? to.slice(5) : to;
        find('[data-range-label]').textContent = (from + ' – ' + finalDate).replaceAll('-', '.');
        if (form.contains(document.activeElement)) dates.focus();
        toggleDates(false);
        for (const preset of period.querySelectorAll('[data-days]')) {
            const dates = recentRange(history, Number(preset.dataset.days));
            preset.setAttribute('aria-pressed', String(dates.from === from && dates.to === to));
        }
        draw();
    }

    function preset(days) {
        const {from, to} = recentRange(history, days);
        applyRange(from, to, true);
    }

    async function load() {
        if (request) return;
        message('일별 기록을 집계하고 있습니다.');
        try {
            request = fetch(root.dataset.url, {headers: {Accept: 'application/json'}, signal: AbortSignal.timeout(30000)});
            const response = await request;
            if (!response.ok) throw new Error('Trend request failed');
            const data = await response.json();
            const byVariant = new Map(data.map(item => [item.variant, item.points]));
            updated = rows.some(row => {
                const latest = byVariant.get(row.variant)?.at(-1);
                return row.exposed !== (latest?.cumulativeExposed ?? 0) ||
                    row.converted !== (latest?.cumulativeConverted ?? 0);
            });
            history = rows.map(({variant}) => ({variant, points: byVariant.get(variant) ?? []}));
            if (!history.some(item => item.points.length)) throw new Error('Empty trend');
            preset(30);
        } catch {
            history = null;
            range = null;
            if (isTimeline()) message('일별 기록을 불러오지 못했습니다. 아래 전체 기간 표는 계속 확인할 수 있습니다.', true);
        } finally {
            request = null;
        }
    }

    buttons.forEach(button => button.addEventListener('click', () => {
        view = button.dataset.view;
        buttons.forEach(other => other.setAttribute('aria-pressed', String(other === button)));
        draw();
        if (isTimeline() && !history) load();
    }));
    retry.addEventListener('click', load);
    form.addEventListener('submit', event => {
        event.preventDefault();
        applyRange(form.elements.from.value, form.elements.to.value);
    });
    form.addEventListener('input', () => form.elements.to.setCustomValidity(''));
    period.querySelectorAll('[data-days]').forEach(button =>
        button.addEventListener('click', () => preset(Number(button.dataset.days))));
    fit.addEventListener('click', () => {
        autoFit = !autoFit;
        zoom = null;
        draw();
    });
    metric.addEventListener('change', draw);
    details.addEventListener('toggle', updateTable);
    root.hidden = false;
    draw();
    let width = root.clientWidth;
    new ResizeObserver(() => {
        if (width === root.clientWidth) return;
        width = root.clientWidth;
        if (!plot.hidden) draw();
    }).observe(root);
}

const panel = document.getElementById('conversion-charts');
if (panel) {
    const library = document.createElement('script');
    library.src = panel.dataset.library;
    library.onload = () => setup(panel, window.echarts);
    library.onerror = () => {
        panel.replaceChildren('그래프를 불러오지 못했습니다. 아래 표에서 통계를 확인하세요.');
        panel.hidden = false;
    };
    document.head.append(library);
}
