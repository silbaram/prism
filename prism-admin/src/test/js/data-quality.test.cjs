const test = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const fs = require('node:fs');
const path = require('node:path');
const script = fs.readFileSync(path.join(__dirname, '../../main/resources/static/js/data-quality.js'), 'utf8');

function setup() {
    const events = {};
    const elements = {
        'quality-auto': { checked: true, addEventListener: (name, fn) => events[name] = fn },
        'quality-error': { hidden: true },
        'quality-report': { replaceWith(next) { elements.report = next; } }
    };
    const requests = [];
    const document = { getElementById: id => elements[id], addEventListener: (name, fn) => events[name] = fn };
    vm.runInNewContext(script, {
        document, location: { href: '/quality' }, AbortSignal,
        setInterval(fn, ms) { assert.equal(ms, 60000); events.tick = fn; },
        fetch: (_, options) => new Promise(resolve => {
            assert.equal(options.redirect, 'error');
            requests.push(page => resolve({ok: true, text: async () => page}));
        }),
        DOMParser: class { parseFromString(page) { return { getElementById: id => page[id] }; } }
    });
    return { elements, events, document, requests, auto: elements['quality-auto'] };
}

test('quality refresh skips hidden tabs, overlapping requests and results after opting out', async () => {
    const { elements, events, document, requests, auto } = setup();
    document.hidden = true;
    await events.tick();
    assert.equal(requests.length, 0);
    document.hidden = false;
    const pending = events.visibilitychange();
    await events.tick();
    assert.equal(requests.length, 1);
    auto.checked = false;
    requests[0]({'quality-report': 'old'});
    await pending;
    assert.equal(elements.report, undefined);
    await events.tick();
    assert.equal(requests.length, 1);
});

test('quality refresh warns on invalid content, clears the warning and stops after pause', async () => {
    const { elements, events, requests, auto } = setup();
    const bad = events.tick();
    requests[0]({});
    await bad;
    assert.equal(elements['quality-error'].hidden, false);
    const next = events.tick();
    requests[1]({'quality-report': 'paused'});
    await next;
    assert.equal(elements.report, 'paused');
    assert.equal(elements['quality-error'].hidden, true);
    assert.equal(auto.disabled, true);
    await events.tick();
    assert.equal(requests.length, 2);
});
