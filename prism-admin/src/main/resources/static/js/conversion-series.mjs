const DAY = 86400000;
const iso = time => new Date(time).toISOString().slice(0, 10);
const colors = ['#6247d7', '#008577', '#c05817', '#2e6cca', '#bb4575', '#687032', '#8148a4', '#386679'];

export const color = index => colors[index % colors.length];
export const count = value => value.toLocaleString('ko-KR');
export const percent = value => value == null ? '—' : value.toFixed(2) + '%';

export function basisLabel(name, planned) {
    if (name == null) return '대조군 없음';
    return (planned ? '분석 계획 대조군 ' : '기본 대조군 ') + name + ' 기준';
}

export function change(rate, control) {
    if (rate == null || control == null) return {points: null, relative: null};
    const points = rate - control;
    return {points, relative: control === 0 ? null : points / control * 100};
}

export function signed(value, unit) {
    if (value == null) return '—';
    const magnitude = Math.abs(value).toFixed(2);
    const sign = magnitude === '0.00' ? '' : value > 0 ? '+' : '−';
    return sign + magnitude + unit;
}

// Fit only the outer gaps. Missing days between cohorts must remain visible.
export function exposureWindow({variants, dates}, selected) {
    let start = dates.length, end = -1;
    for (const {variant, values} of variants) {
        if (selected[variant] === false) continue;
        values.forEach(({exposed}, i) => {
            if (exposed) {
                start = Math.min(start, i);
                end = Math.max(end, i);
            }
        });
    }
    return end < 0 ? null : {startValue: start, endValue: end};
}

export function recentRange(series, days) {
    const end = series.reduce((last, item) => item.points.length ? Math.max(last, Date.parse(item.points.at(-1).day)) : last, -Infinity);
    return {from: iso(end - (days - 1) * DAY), to: iso(end)};
}

// The server sends only days on which a count changed. Carry forward lifetime totals,
// including the last observation before the displayed range, but never interpolate CVR.
export function calendar(series, from, to) {
    const start = Date.parse(from), end = Date.parse(to);
    const length = (end - start) / DAY + 1;
    if (!Number.isInteger(length) || length < 1 || length > 366) {
        throw new RangeError('시작일부터 종료일까지 1~366일을 선택하세요.');
    }
    const dates = Array.from({length}, (_, i) => iso(start + i * DAY));
    return {
        dates,
        variants: series.map(({variant, points}) => {
            let index = 0, previous;
            const values = dates.map(day => {
                while (index < points.length && points[index].day <= day) previous = points[index++];
                const current = previous?.day === day ? previous : null;
                const exposed = current?.exposed ?? 0;
                const converted = current?.cohortConverted ?? 0;
                return {
                    exposed, converted, rate: exposed ? converted / exposed * 100 : null,
                    cumulativeExposed: previous?.cumulativeExposed ?? 0,
                    cumulativeConverted: previous?.cumulativeConverted ?? 0
                };
            });
            return {variant, values};
        })
    };
}

const axis = {
    axisTick: {show: false}, axisLine: {show: false},
    axisLabel: {color: '#626579', fontSize: 12, hideOverlap: true},
    splitLine: {lineStyle: {color: '#e8e8f3', type: 'dashed'}}
};

// Use text nodes for user-defined variant names, even when ECharts renders HTML tooltips.
function tooltip(lines) {
    return {
        trigger: 'axis', confine: true, axisPointer: {type: 'shadow'},
        backgroundColor: '#fff', borderWidth: 1, borderColor: '#e2e3ef', padding: [9, 14],
        extraCssText: 'box-shadow: 0 5px 22px #25213b1a; border-radius: 10px;',
        textStyle: {color: '#35334d', fontSize: 12},
        formatter(params) {
            if (!params.length) return '';
            const text = document.createElement('div');
            text.className = 'prism-chart-tooltip';
            text.textContent = lines(params).join('\n');
            return text;
        }
    };
}

function gradient(start, end, vertical = false) {
    return {type: 'linear', x: 0, y: 0, x2: vertical ? 0 : 1, y2: vertical ? 1 : 0,
        colorStops: [{offset: 0, color: start}, {offset: 1, color: end}]};
}

// Focus every interval on the same percentage scale. Bars keep their zero baseline.
function intervalScale(rows) {
    if (!rows.length) return {min: 0, max: 100};
    const low = Math.min(...rows.map(row => row.lower));
    const high = Math.max(...rows.map(row => row.upper));
    const span = Math.max(.05, high - low);
    const target = span / 5;
    const unit = 10 ** Math.floor(Math.log10(target));
    const step = [1, 2, 5, 10].find(n => n * unit >= target) * unit;
    const min = Math.floor((low - span * .1) / step) * step;
    const max = Math.ceil((high + span * .1) / step) * step;
    return {min: Math.max(0, +min.toFixed(2)), max: Math.min(100, +max.toFixed(2)), interval: step};
}

function whisker({coordSys}, api) {
    const index = api.value(0);
    const [low, y] = api.coord([api.value(1), index]);
    const [high] = api.coord([api.value(2), index]);
    const [center] = api.coord([api.value(3), index]);
    const ink = color(index);
    const {x: left, width} = coordSys;
    const clamp = (x, margin) => {
        const inset = Math.min(width / 2, margin);
        return Math.min(left + width - inset, Math.max(left + inset, x));
    };
    const dot = (cx, r, fill, stroke, lineWidth) => ({
        type: 'circle', shape: {cx, cy: y, r}, style: {fill, stroke, lineWidth}
    });
    const label = (text, x, dy, primary = false) => ({
        type: 'text', style: {text, x, y: y + dy, align: 'center', verticalAlign: 'middle',
            font: primary ? 'bold 16px sans-serif' : '12px sans-serif', fill: primary ? ink : '#595d75',
            stroke: '#fff', lineWidth: 4}
    });
    // Only move the labels when space is tight. The band and point stay at their exact values.
    const narrow = high - low < 30;
    const bounds = high - low >= 70
        ? [label(percent(api.value(1)), clamp(low, 19), 24), label(percent(api.value(2)), clamp(high, 19), 24)]
        : [label(percent(api.value(1)) + ' – ' + percent(api.value(2)), clamp((low + high) / 2, 59), 24)];
    return {type: 'group', children: [
        {type: 'rect', shape: {x: left, y: y - 2, width, height: 4, r: 2}, style: {fill: '#eeeff6'}},
        {type: 'rect', shape: {x: low, y: y - 8, width: high - low, height: 16, r: 8},
            style: {fill: ink, opacity: .17}},
        {type: 'line', shape: {x1: low, y1: y, x2: high, y2: y}, style: {stroke: ink, lineWidth: 3}},
        dot(low, narrow ? 2 : 4, '#fff', ink, 2), dot(high, narrow ? 2 : 4, '#fff', ink, 2),
        dot(center, narrow ? 8 : 13, ink + '26'), dot(center, narrow ? 5 : 9, ink, '#fff', narrow ? 1.5 : 3),
        label(percent(api.value(3)), clamp(center, 33), -26, true), ...bounds
    ]};
}

export function comparisonOptions(rows, interval, compact) {
    const measured = rows.filter(row => row.rate != null);
    const limit = Math.max(0, ...measured.map(row => row.rate));
    const scale = interval ? intervalScale(measured)
        : {min: 0, max: limit === 0 ? 1 : Math.min(100, Math.ceil(limit * 1.08))};
    const maxNameWidth = compact ? 50 : 90;
    const nameWidth = Math.min(maxNameWidth, Math.max(20, ...rows.map(row => row.variant.length * 12)));
    return {
        animation: false,
        grid: {top: interval ? 6 : 10, bottom: interval ? 34 : 30, left: nameWidth + 34, right: interval ? 26 : 74},
        xAxis: {...axis, type: 'value', ...scale,
            splitNumber: compact ? 3 : 5,
            axisLabel: {...axis.axisLabel, formatter: '{value}%',
                ...(interval ? {showMinLabel: true, showMaxLabel: true} : {})}},
        yAxis: {...axis, type: 'category', inverse: true, splitLine: {show: false},
            data: rows.map((row, i) => ({
                value: row.variant, textStyle: {color: color(i), fontWeight: 700, fontSize: 14,
                    backgroundColor: color(i) + '15', borderRadius: 9, padding: [8, 10]}
            })),
            axisLabel: {...axis.axisLabel, width: nameWidth < maxNameWidth ? undefined : nameWidth,
                overflow: 'truncate', interval: 0,
                margin: 20,
                fontWeight: 650, color: '#45465c'}},
        tooltip: tooltip(params => {
            const row = rows[interval ? params[0].value[0] : params[0].dataIndex];
            if (row.rate == null) return [row.variant, '노출 없음'];
            return [row.variant, '전환율  ' + percent(row.rate),
                '전환 / 노출  ' + count(row.converted) + ' / ' + count(row.exposed),
                '95% 구간  ' + percent(row.lower) + ' – ' + percent(row.upper)];
        }),
        series: interval ? [{
            type: 'custom', renderItem: whisker, encode: {x: [1, 2, 3], y: 0},
            data: rows.flatMap((row, i) => row.rate == null ? [] : [[i, row.lower, row.upper, row.rate]])
        }] : [{
            type: 'bar', barWidth: 22, showBackground: true, backgroundStyle: {color: '#f4f4fa', borderRadius: 7},
            itemStyle: {borderRadius: 7},
            label: {show: true, position: 'right', distance: 8, color: '#36344e', fontSize: 13, fontWeight: 700,
                formatter: item => item.value == null ? "노출 없음" : percent(item.value)},
            data: rows.map((row, i) => ({value: row.rate, label: {color: color(i)},
                itemStyle: {color: gradient(color(i), color(i) + 'ce')}}))
        }]
    };
}

export function timelineOptions(calendar, metric, selected = {}, zoomRange = null, width = 640) {
    const {dates, variants} = calendar;
    const daily = metric === 'rate';
    const zoom = dates.length > 1;
    const visibleDays = zoomRange ? zoomRange.endValue - zoomRange.startValue + 1 : dates.length;
    const stride = Math.max(1, Math.ceil(visibleDays * 16 / Math.max(width - 60, 100)));
    const largest = Math.max(0, ...variants.map(v => v.values.at(-1)[metric] ?? 0));
    const labelWidth = Math.min(100, count(largest).length * 8 + 21);
    return {
        animation: false,
        legend: {show: false, selected},
        grid: {left: 6, right: daily ? 14 : labelWidth, bottom: zoom ? 48 : 8, top: 18, containLabel: true},
        xAxis: {...axis, type: 'category', data: dates, boundaryGap: true, splitLine: {show: false},
            axisLabel: {...axis.axisLabel, formatter: day => day.slice(5).replace('-', '/'), margin: 12}},
        yAxis: {...axis, type: 'value', min: 0, splitNumber: 4,
            ...(daily ? {max: ({max}) => Math.min(100, Math.max(1, Math.ceil((max || 0) * 1.15))),
                axisLabel: {...axis.axisLabel, formatter: '{value}%'}} : {minInterval: 1})},
        dataZoom: zoom ? [{type: 'slider', ...zoomRange, throttle: 80, bottom: 4, height: 22, filterMode: 'filter', handleSize: '110%',
            handleStyle: {color: '#fff', borderColor: '#8372df'}, moveHandleStyle: {color: '#c4b9fc'},
            selectedDataBackground: {lineStyle: {color: '#9686eb'}, areaStyle: {color: '#dcd6fc'}},
            borderColor: '#e2e1f2', fillerColor: 'rgba(98,71,215,.13)', showDetail: false,
            brushSelect: true, xAxisIndex: 0}] : [],
        tooltip: tooltip(params => {
            const day = params[0].dataIndex;
            return [dates[day] + ' UTC', ...params.map(item => {
                const point = variants[item.seriesIndex].values[day];
                const value = daily ? (point.exposed
                    ? percent(point.rate) + ' (' + count(point.converted) + ' / ' + count(point.exposed) + ')'
                    : '첫 노출 없음') : count(point[metric]) + '명';
                return item.seriesName + '   ' + value;
            })];
        }),
        series: variants.map((variant, index) => ({
            name: variant.variant, type: 'line', smooth: false, connectNulls: false,
            symbol: ['circle', 'diamond', 'triangle', 'rect'][index % 4],
            showAllSymbol: true,
            symbolSize: (_, {dataIndex: i}) => {
                // Keep isolated cohorts and both ends of each line visible at any density.
                const edge = variant.values[i - 1]?.[metric] == null || variant.values[i + 1]?.[metric] == null;
                return edge || (daily && i % stride === 0) ? (stride === 1 ? 7 : 5) : 0;
            },
            endLabel: daily ? undefined : {
                show: true, color: color(index), fontWeight: 700, fontSize: 12, distance: 5,
                formatter: item => count(item.value) + '명'
            },
            labelLayout: daily ? undefined : {moveOverlap: 'shiftY'},
            lineStyle: {width: 2.5}, itemStyle: {color: color(index)}, emphasis: {focus: 'series'},
            areaStyle: daily ? undefined : {color: gradient(color(index) + '42', color(index) + '05', true)}, step: daily ? false : 'end',
            data: variant.values.map(value => value[metric])
        }))
    };
}
