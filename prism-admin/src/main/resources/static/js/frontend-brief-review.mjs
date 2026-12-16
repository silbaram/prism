// Compare the values delivered to the same feature, independently of JSON key order or traffic.
export function matchingSettings(experiment) {
    if (!experiment.featureKey) return [];
    const keys = Object.keys(experiment.defaults);
    const groups = new Map();
    experiment.variants.forEach(({values}, index) => {
        const key = JSON.stringify(keys.map(name => values[name]));
        if (!groups.has(key)) groups.set(key, []);
        groups.get(key).push(index);
    });
    return [...groups.values()].filter(indices => indices.length > 1);
}

export function compareVariants(experiment, items, weights, base, against) {
    const left = experiment.variants[base], right = experiment.variants[against];
    const changes = [];
    function add(label, a, b) {
        changes.push({label, a, b, changed: a !== b});
    }
    for (const key of Object.keys(experiment.defaults || {})) {
        add(key, JSON.stringify(left.values[key]), JSON.stringify(right.values[key]));
    }
    add('트래픽 비중', weights[base] + '%', weights[against] + '%');
    add('화면 설명', items[base].text.trim(), items[against].text.trim());
    return changes;
}

const vague = /적당히|알아서|예쁘게|멋지게|보기 좋게|더 좋게|대충|추후 결정|\b(?:todo|tbd)\b/i;

export function reviewDraft(draft, groups, featureKey) {
    const findings = [];
    const warn = (field, text) => findings.push({field, text});
    const target = draft.target.trim();
    if (target && (vague.test(target) || /^(화면|페이지|버튼|컴포넌트|UI)$/i.test(target))) {
        warn('target', '어느 화면의 어떤 영역인지 구체적으로 지정하세요.');
    }
    if (vague.test(draft.intent)) warn('intent', '변경 의도에 사용자 행동과 기대 효과를 적어 주세요.');
    const descriptions = new Map();
    draft.items.forEach(({name, text}, index) => {
        const description = text.trim();
        if (!description) return;
        if (vague.test(description)) warn(index, name + ' · 바꿀 요소와 표시 방식을 구체적으로 적어 주세요.');
        if (!featureKey) {
            if (!descriptions.has(description)) descriptions.set(description, []);
            descriptions.get(description).push(index);
        }
    });

    const names = indices => indices.map(index => draft.items[index].name).join(', ');
    for (const indices of groups) {
        const texts = new Set(indices.map(i => draft.items[i].text.trim()).filter(Boolean));
        if (texts.size > 1) {
            findings.push({field: indices.find(i => draft.items[i].text.trim()), conflict: true, text: names(indices) +
                ' · 설정값은 같지만 지시가 다릅니다. 서로 다른 화면이 필요하면 실험 설정을 수정하세요.'});
        } else {
            warn(indices[0], names(indices) + ' · 같은 설정값을 사용합니다. 의도한 비교인지 확인하세요.');
        }
    }
    for (const indices of descriptions.values()) {
        if (indices.length > 1) warn(indices[0], names(indices) + ' · 화면 설명이 같습니다. 의도한 비교인지 확인하세요.');
    }
    return findings;
}

export function setupComparison(get, experiment, weights, draft) {
    const base = get('base'), against = get('against'), only = get('only-diff');
    if (!base) return () => {};
    const table = get('diff');
    const document = table.ownerDocument;
    const participating = weights.findIndex((weight, i) => i !== Number(base.value) && Number(weight) > 0);
    against.value = participating >= 0 ? String(participating) : (base.value === '0' ? '1' : '0');

    function render() {
        const changes = compareVariants(experiment, draft().items, weights, Number(base.value), Number(against.value));
        const changed = changes.filter(row => row.changed);
        get('diff-count').textContent = changes.length + '개 중 ' + changed.length + '개 변경';
        get('base-name').textContent = experiment.variants[base.value].name;
        get('against-name').textContent = experiment.variants[against.value].name;
        get('no-diff').hidden = !only.checked || !!changed.length;
        const fragment = document.createDocumentFragment();
        for (const row of only.checked ? changed : changes) {
            const tr = document.createElement('tr');
            tr.dataset.changed = row.changed;
            const heading = document.createElement('th');
            heading.scope = 'row';
            heading.textContent = row.label;
            tr.append(heading);
            for (const text of [row.a, row.b]) {
                const cell = document.createElement('td');
                cell.textContent = text || '미입력';
                tr.append(cell);
            }
            fragment.append(tr);
        }
        table.replaceChildren(fragment);
    }

    let previousBase = base.value;
    function selectPair() {
        if (base.value === against.value) against.value = previousBase;
        for (const option of against.options) option.disabled = option.value === base.value;
        previousBase = base.value;
        render();
    }
    base.addEventListener('change', selectPair);
    against.addEventListener('change', render);
    only.addEventListener('change', render);
    selectPair();
    return render;
}
