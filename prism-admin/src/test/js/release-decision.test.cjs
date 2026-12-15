const {test} = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const {join} = require('node:path');
const {runInNewContext} = require('node:vm');

const script = readFileSync(join(__dirname, '../../main/resources/static/js/release-decision.js'), 'utf8');

test('only the selected exception can submit a reason, including after history restoration', () => {
    const reason = {};
    const listeners = {};
    const selected = {dataset: {}};
    const form = {
        querySelector: () => selected,
        addEventListener: (type, callback) => { listeners[type] = callback; }
    };
    const panel = {closest: () => form, querySelector: () => reason};
    runInNewContext(script, {
        document: {querySelector: () => panel},
        window: {addEventListener: form.addEventListener}
    });
    function check(required) {
        assert.equal(panel.hidden, !required);
        assert.equal(reason.disabled, !required);
        assert.equal(reason.required, required);
    }
    check(false);
    selected.dataset.reasonRequired = 'true';
    listeners.change();
    check(true);
    selected.dataset.reasonRequired = 'false';
    listeners.change();
    check(false);
    selected.dataset.reasonRequired = 'true';
    listeners.pageshow();
    check(true);
    delete selected.dataset.reasonRequired;
    listeners.change();
    check(false);
});
