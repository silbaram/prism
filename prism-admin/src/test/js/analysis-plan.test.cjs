const {test} = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const {join} = require('node:path');
const {runInNewContext} = require('node:vm');

const script = readFileSync(join(__dirname, '../../main/resources/static/js/analysis-plan.js'), 'utf8');

function element(value = '', choices = []) {
    return {
        value, options: choices.map(value => ({value, textContent: value, dataset: {}})),
        get selectedOptions() { return this.options.filter(option => option.value === this.value); },
        addEventListener(type, callback) { this[type] = callback; },
        focus() {}
    };
}

test('metric presets and changing populations only submit relevant analysis fields', () => {
    const preset = Object.assign(element(), {textContent: '주문당 상품 수', dataset: {metric: 'ITEMS'}});
    const metric = element('CONVERSION_RATE', ['CONVERSION_RATE', 'CUSTOM']);
    const numerator = element('NET_REVENUE', ['NET_REVENUE', 'ITEMS', 'VALID_ORDERS', 'EVENTS']);
    const denominator = element('VALID_ORDERS', ['VALID_ORDERS', 'USERS', 'ACTIVE_USERS']);
    const builder = {querySelectorAll: () => [preset]};
    const fields = {
        primaryMetric: metric, numerator, denominator, metricName: element(), outcomeHours: element('24'),
        revenueCurrency: element('usd'), 'metric-builder': builder, 'metric-preview': {},
        'metric-help': {}, 'revenue-options': {}, 'conversion-options': {}
    };
    const window = element();
    runInNewContext(script, {document: {getElementById: id => fields[id]}, window});
    assert.equal(builder.disabled, true);
    metric.value = 'CUSTOM';
    metric.change();
    assert.equal(builder.hidden, false);
    assert.equal(fields['conversion-options'].disabled, true);
    preset.click();
    assert.equal(fields.outcomeHours.value, '168');
    assert.equal(numerator.value, 'ITEMS');
    assert.equal(fields.revenueCurrency.required, true);
    assert.match(fields['metric-preview'].textContent, /주문당 상품 수.*USD.*168시간/);

    fields.outcomeHours.value = '72';
    numerator.value = 'EVENTS';
    numerator.change();
    assert.equal(fields.revenueCurrency.disabled, true);
    assert.equal(denominator.value, 'USERS');
    assert.equal(denominator.options[0].disabled, true);
    denominator.value = 'ACTIVE_USERS';
    numerator.value = 'VALID_ORDERS';
    numerator.change();
    assert.match(fields['metric-preview'].textContent, /유효 구매자 수.*72시간/);

    metric.value = 'CONVERSION_RATE';
    window.pageshow();
    assert.equal(builder.disabled, true);
    assert.equal(fields.revenueCurrency.disabled, true);
    assert.equal(fields['conversion-options'].disabled, false);
});
