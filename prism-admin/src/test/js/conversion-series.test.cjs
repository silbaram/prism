const {test, before} = require('node:test');
const assert = require('node:assert/strict');

let calendar, recentRange, timelineOptions, comparisonOptions, change, signed, exposureWindow;
before(async () => {
    ({calendar, recentRange, timelineOptions, comparisonOptions, change, signed, exposureWindow} =
        await import('../../main/resources/static/js/conversion-series.mjs'));
});

const series = [
    {variant: 'A', points: [
        {day: '2026-01-31', exposed: 4, cohortConverted: 1, cumulativeExposed: 4, cumulativeConverted: 0},
        {day: '2026-02-02', exposed: 0, cohortConverted: 0, cumulativeExposed: 4, cumulativeConverted: 1},
        {day: '2026-02-03', exposed: 2, cohortConverted: 0, cumulativeExposed: 6, cumulativeConverted: 1}
    ]},
    {variant: 'B', points: []}
];

test('a delayed conversion changes lifetime totals on the event day and CVR on the first exposure day', () => {
    const days = calendar(series, '2026-01-31', '2026-02-03');
    const daily = timelineOptions(days, 'rate');
    assert.deepEqual(daily.series[0].data, [25, null, null, 0]);
    assert.equal(daily.series[0].connectNulls, false);
    assert.deepEqual(daily.series[1].data, [null, null, null, null]);
    assert.deepEqual(timelineOptions(days, 'cumulativeConverted').series[0].data, [0, 0, 1, 1]);
});

test('zooming into a range preserves earlier users and UTC dates, including a variant with no exposure', () => {
    const days = calendar(series, '2026-02-01', '2026-02-03');
    assert.deepEqual(days.dates, ['2026-02-01', '2026-02-02', '2026-02-03']);
    const cumulative = timelineOptions(days, 'cumulativeExposed', {A: true, B: false});
    assert.deepEqual(cumulative.legend.selected, {A: true, B: false});
    assert.deepEqual(cumulative.series[0].data, [4, 4, 6]);
    assert.deepEqual(cumulative.series[1].data, [0, 0, 0]);
    assert.deepEqual(recentRange(series, 7), {from: '2026-01-28', to: '2026-02-03'});
    assert.deepEqual(recentRange([...series].reverse(), 7), {from: '2026-01-28', to: '2026-02-03'});
});

test('the date window includes both endpoints, covers a leap year and enforces the maximum', () => {
    assert.equal(calendar(series, '2024-01-01', '2024-12-31').dates.length, 366);
    assert.throws(() => calendar(series, '2024-01-01', '2025-01-01'), RangeError);
    assert.throws(() => calendar(series, '2025-01-02', '2025-01-01'), RangeError);
    assert.throws(() => calendar(series, '', ''), RangeError);
    const single = calendar(series, '2026-02-03', '2026-02-03');
    assert.equal(timelineOptions(single, 'rate').dataZoom.length, 0);
});

test('bars and intervals use the supplied rates and bounds and preserve rows without data', () => {
    const rows = [
        {variant: 'none', rate: null}, {variant: 'zero', rate: 0, lower: 0, upper: 22.6},
        {variant: 'all', rate: 100, lower: 46.4, upper: 100}
    ];
    const bars = comparisonOptions(rows, false, false);
    assert.deepEqual(bars.series[0].data.map(item => item.value), [null, 0, 100]);
    const intervals = comparisonOptions(rows, true, true);
    assert.deepEqual(intervals.series[0].data, [[1, 0, 22.6, 0], [2, 46.4, 100, 100]]);
    assert.equal(intervals.xAxis.max, 100);
});

test('intervals share one focused percent scale without moving the comparison bar baseline', () => {
    const rows = [
        {variant: 'A', rate: 12.47, lower: 11.38, upper: 13.65},
        {variant: 'B', rate: 16.59, lower: 15.34, upper: 17.93},
        {variant: 'C', rate: null}
    ];
    const {min, max, interval} = comparisonOptions(rows, true, false).xAxis;
    assert.ok(min > 0 && min <= rows[0].lower);
    assert.ok(max >= rows[1].upper && max <= 100);
    assert.ok(interval > 0);
    assert.equal(comparisonOptions(rows, false, false).xAxis.min, 0);
    for (const rate of [0, 0.001, 12.345, 99.999, 100]) {
        const {min, max} = comparisonOptions([{variant: 'A', rate, lower: rate, upper: rate}], true, true).xAxis;
        assert.ok(0 <= min && min <= rate && rate <= max && max <= 100 && min < max);
    }
});

test('narrow plots group the bounds without shifting the measured rate or interval', () => {
    const rows = [{variant: 'A', rate: 12.47, lower: 11.38, upper: 13.65}];
    const series = comparisonOptions(rows, true, false).series[0];
    for (const width of [135, 600]) {
        const position = value => (value - 10) / 10 * width;
        const {children} = series.renderItem({coordSys: {x: 0, width}}, {
            value: index => series.data[0][index],
            coord: ([value]) => [position(value), 50]
        });
        const bounds = children.find(item => item.type === 'line').shape;
        assert.equal(bounds.x1, position(11.38));
        assert.equal(bounds.x2, position(13.65));
        const labels = children.filter(item => item.type === 'text').map(item => item.style.text);
        assert.deepEqual(labels, width === 135 ? ['12.47%', '11.38% – 13.65%'] : ['12.47%', '11.38%', '13.65%']);
    }
});

test('baseline differences use unrounded rates and distinguish zero from missing observations', () => {
    assert.deepEqual(change(15, 10), {points: 5, relative: 50});
    assert.deepEqual(change(0, 10), {points: -10, relative: -100});
    assert.deepEqual(change(0, 0), {points: 0, relative: null});
    assert.deepEqual(change(10, 0), {points: 10, relative: null});
    for (const result of [change(null, 10), change(1, null)]) {
        assert.deepEqual(result, {points: null, relative: null});
    }
    assert.equal(signed(change(1595 / 3067 * 100, 1218 / 3134 * 100).points, '%p'), '+13.14%p');
    assert.equal(signed(-0.0003, '%p'), '0.00%p');
    assert.equal(signed(-1.25, '%'), '−1.25%');
    assert.equal(signed(null, '%'), '—');
});

test('fitting uses visible cohorts, including zero CVR days and preserving gaps in the data', () => {
    const data = calendar(series, '2026-01-01', '2026-02-05');
    const fit = exposureWindow(data, {A: true, B: false});
    assert.deepEqual(fit, {startValue: 30, endValue: 33});
    assert.equal(exposureWindow(data, {A: false, B: true}), null);
    const fitted = timelineOptions(data, 'rate', {}, fit, 320);
    assert.equal(fitted.dataZoom[0].startValue, 30);
    assert.equal(fitted.dataZoom[0].endValue, 33);
    assert.deepEqual(fitted.series[0].data.slice(30, 34), [25, null, null, 0]);
    assert.deepEqual(exposureWindow(calendar(series, '2026-02-01', '2026-02-05'), {}), {startValue: 2, endValue: 2});
});

test('dense daily plots reduce marker density while retaining isolated days and cumulative endpoint labels', () => {
    const data = calendar(series, '2026-01-01', '2026-02-05');
    const daily = timelineOptions(data, 'rate', {}, null, 320).series[0];
    assert.ok(daily.symbolSize(25, {dataIndex: 30}) > 0);
    const values = Array.from({length: 30}, () => ({rate: 5, cumulativeConverted: 1234}));
    const dense = {dates: data.dates.slice(0, 30), variants: [{variant: 'A', values}]};
    assert.equal(timelineOptions(dense, 'rate', {}, null, 320).series[0].symbolSize(5, {dataIndex: 1}), 0);
    assert.ok(timelineOptions(dense, 'rate', {}, null, 720).series[0].symbolSize(5, {dataIndex: 1}) > 0);
    const cumulative = timelineOptions(dense, 'cumulativeConverted').series[0];
    assert.equal(cumulative.endLabel.formatter({value: 1234}), '1,234명');
});
