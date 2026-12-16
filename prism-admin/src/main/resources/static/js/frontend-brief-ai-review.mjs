const categories = new Map([
    ['CLARITY', '표현 명확성'], ['ALIGNMENT', '변경 의도와 일치 여부'],
    ['SETTINGS', '설정과 화면의 일치 여부'], ['DISTINCTION', '변형 간 차이']
]);

// Keep optional provider feedback outside the draft, export and implementation checklist.
export function setupAiReview({get, experiment, rows, getDraft, request, focusField, document}) {
    const panel = get('ai-review');
    if (!panel) return;
    const submit = get('ai-request'), status = get('ai-status'), count = get('ai-count');
    const list = get('ai-findings'), disclosure = get('ai-data'), preview = get('ai-payload');
    const fields = new Map([['screen', ['대상 화면', get('target')]], ['intent', ['변경 의도', get('intent')]]]);
    rows.forEach((row, i) => fields.set(String(i + 1), [row.name + ' 화면', row.input]));
    let generation = 0, busy = false, reviewed = false;

    function data() {
        const draft = getDraft();
        return {screen: draft.target.trim(), intent: draft.intent.trim(), displays: draft.items.map(item => item.text.trim())};
    }

    function showData() {
        if (!disclosure.open || panel.hidden) {
            preview.textContent = '';
            return;
        }
        const {screen, intent, displays} = data();
        const variants = {};
        experiment.variants.forEach(({values}, i) => {
            variants[i + 1] = {display: displays[i], values: values || {}};
        });
        preview.textContent = JSON.stringify({screen, intent, variants}, null, 2);
    }
    disclosure.addEventListener('toggle', showData);

    function refresh(blocked) {
        panel.hidden = blocked;
        const draft = getDraft();
        const missing = !draft.target.trim() ? '대상 화면을 입력하세요.' :
            !experiment.featureKey && !draft.items.some(item => item.text.trim()) ? '변형별 화면을 하나 이상 입력하세요.' : '';
        get('ai-hint').textContent = missing || (!draft.intent.trim() ? '변경 의도에 가설을 적으면 화면과의 일관성도 검토합니다.' : '');
        submit.disabled = blocked || busy || !!missing;
        submit.textContent = busy ? '검토 중…' : reviewed ? 'AI 검토 다시 요청' : 'AI 검토 요청';
        showData();
    }

    function invalidate() {
        generation++;
        if (reviewed || busy) status.textContent = '입력 내용이 바뀌었습니다. 현재 초안으로 다시 검토하세요.';
        else status.textContent = '';
        reviewed = false;
        count.textContent = '선택';
        list.replaceChildren();
    }

    function renderItem({category, field, reason, suggestion}) {
        if (!categories.has(category) || !fields.has(field) ||
            [reason, suggestion].some(text => typeof text !== 'string' || !text.trim() || text.length > 160)) throw new Error();
        const [label, input] = fields.get(field);
        const item = document.createElement('li');
        const title = document.createElement('strong'), detail = document.createElement('p');
        const advice = document.createElement('p'), move = document.createElement('button');
        title.textContent = label + ' · ' + categories.get(category);
        detail.textContent = reason;
        advice.textContent = '제안 · ' + suggestion;
        move.type = 'button';
        move.textContent = '입력란으로 이동';
        move.setAttribute('aria-label', label + ' 입력란으로 이동');
        move.addEventListener('click', () => focusField(input));
        for (const element of [title, detail, advice, move]) item.append(element);
        return item;
    }

    submit.addEventListener('click', async () => {
        if (submit.disabled || busy) return;
        const requested = generation;
        const {screen, intent, displays} = data();
        busy = true;
        refresh(false);
        status.textContent = 'AI가 화면 설명과 변형 간 차이를 검토하고 있습니다…';
        try {
            const response = await request(submit.dataset.url, {screen, intent, displays: JSON.stringify(displays)});
            if (!response.ok) throw new Error();
            const findings = await response.json();
            if (requested !== generation) return;
            if (!Array.isArray(findings) || findings.length > 5) throw new Error();
            const items = findings.map(renderItem);
            list.replaceChildren();
            items.forEach(item => list.append(item));
            reviewed = true;
            count.textContent = '의견 ' + items.length + '건';
            status.textContent = items.length ? '의견 ' + items.length + '건을 확인하고 필요한 부분을 직접 수정하세요.' :
                'AI가 추가 문제를 찾지 못했습니다. 실제 화면과 일치하는지 확인하세요.';
        } catch {
            if (requested === generation) status.textContent = 'AI 검토 결과를 받지 못했습니다. ' +
                (reviewed ? '아래는 이전 검토 결과입니다.' : '직접 점검하거나 다시 요청하세요.');
        } finally {
            busy = false;
            refresh(panel.hidden);
        }
    });
    return {refresh, invalidate};
}
