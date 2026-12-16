import {
    applySuggestion, briefProgress, buildPrompt, changeContext, hasInput, importMatching, newDraft, parseDraft,
    readExperiment, sameExperiment, undoSuggestion
} from './frontend-brief-model.mjs';

import {setupAiReview} from './frontend-brief-ai-review.mjs';
import {matchingSettings, reviewDraft, setupComparison} from './frontend-brief-review.mjs';

const panel = globalThis.document?.getElementById('frontend-brief');
if (panel) setupBrief(panel);

export function setupBrief(panel, browser = window) {
    const get = id => panel.querySelector('#brief-' + id);
    const {version, csrf, versionUrl, owner, stage} = panel.dataset;
    const target = get('target'), intent = get('intent'), framework = get('framework');
    const hypothesis = get('hypothesis'), suggest = get('suggest'), notice = get('suggestion-status');
    const ack = get('ack');
    ack.checked = false;
    const checklistDraft = browser.document?.getElementById('implementation-draft');
    browser.document?.getElementById('implementation-open')?.addEventListener('click', () => { panel.open = true; });
    const preview = get('preview'), status = get('status'), next = get('next');
    const conflict = get('conflict'), original = get('original'), draftStatus = get('draft-status');
    const rows = [...panel.querySelectorAll('[data-variant]')].map(node => ({
        name: node.dataset.variant, weight: node.dataset.weight,
        settings: node.querySelector('code')?.textContent,
        input: node.querySelector('textarea'),
        state: node.querySelector('.prism-brief-state'),
        review: node.querySelector('.prism-brief-review'),
        history: node.querySelector('.prism-brief-history'),
        proposal: node.querySelector('.prism-brief-proposal')
    }));
    if (browser.location.hash === '#frontend-brief') panel.open = true;
    let experiment;
    try {
        experiment = readExperiment(panel.dataset, rows);
    } catch {
        status.textContent = '기능 키의 기본값과 변형별 설정을 확인할 수 없습니다. 실험 설정을 확인한 뒤 가이드를 다시 여세요.';
        get('fields').disabled = true;
        get('quality').hidden = true;
        if (get('ai-review')) get('ai-review').hidden = true;
        if (checklistDraft) checklistDraft.textContent = '설정 오류 · 실험 설정을 수정하세요.';
        next.hidden = true;
        return;
    }

    // The guide's eventName query changes independently of the experiment.
    const key = 'prism.brief:' + JSON.stringify([owner, stage, browser.location.pathname]);
    let draft = newDraft(experiment, version);
    const groups = matchingSettings(experiment);
    const compare = setupComparison(get, experiment, rows.map(row => row.weight), () => draft);
    let previous = null;
    let stale = false, invalidDraft = false;
    let revision = 0, contextRevision = 0;
    let suggesting = false, checking = false;
    const aiReview = setupAiReview({get, experiment, rows, getDraft: () => draft, request, focusField, document: browser.document});

    function warnBeforeLeave(event) {
        event.preventDefault();
        event.returnValue = true;
    }

    function storageFailed() {
        draftStatus.textContent = '임시 저장을 사용할 수 없습니다. 페이지를 떠나기 전에 입력 내용을 보관하세요.';
        if (hasInput(draft)) browser.addEventListener('beforeunload', warnBeforeLeave);
    }

    function storeDraft() {
        browser.removeEventListener('beforeunload', warnBeforeLeave);
        try {
            if (hasInput(draft)) {
                browser.sessionStorage.setItem(key, JSON.stringify(draft));
                draftStatus.textContent = '이 탭에 초안을 임시 저장했습니다.';
            } else {
                browser.sessionStorage.removeItem(key);
                draftStatus.textContent = '이 탭에서만 초안을 임시 저장합니다.';
            }
        } catch {
            storageFailed();
        }
    }

    function restore() {
        let raw;
        try {
            raw = browser.sessionStorage.getItem(key);
        } catch {
            storageFailed();
            return;
        }
        if (!raw) return;
        const saved = parseDraft(raw);
        if (!saved) {
            draftStatus.textContent = '읽을 수 없는 초안입니다. 새로 작성하거나 지워 주세요.';
            invalidDraft = true;
            return;
        }
        panel.open = true;
        if (sameExperiment(draft, saved)) {
            draft = saved;
            draftStatus.textContent = '이 탭에서 작성하던 초안을 복구했습니다.';
        } else {
            draftStatus.textContent = '이전 버전에서 작성한 초안이 있습니다.';
            previous = saved;
            showConflict();
        }
    }

    function showConflict() {
        aiReview?.invalidate();
        const source = previous || draft;
        const describe = data => data.key + ' · 목표 ' + (data.goal || '없음') + ' · 변형 ' + data.items.map(item => item.name).join(', ') +
            ' · 기능 키 ' + (data.feature || '없음') + ' · 버전 ' + data.version;
        get('warning').textContent = previous
            ? '실험 설정이 바뀌었습니다. 화면과 변경 의도, 이름이 같은 변형의 문구만 가져와 다시 확인하거나 초안을 지우세요.'
            : '실험이 변경되어 복사와 저장을 중단했습니다. 입력 내용을 보관하고 최신 설정을 불러오세요.';
        get('comparison').textContent = '이전 · ' + describe(source) + (previous ? '\n현재 · ' + describe(draft) : '');
        original.value = ['대상 화면  ' + source.target, '프레임워크  ' + source.framework, '변경 의도  ' + source.intent,
            ...source.items.map(item => item.name + ' 화면  ' + item.text)].join('\n');
        get('reload').hidden = !!previous;
        get('import').hidden = !previous;
        get('fields').disabled = true;
        conflict.hidden = false;
        panel.open = true;
        preview.value = '';
        get('contents').open = false;
        status.textContent = '';
        resetSuggestions();
    }

    function updateButtons() {
        const blocked = stale || !!previous;
        aiReview?.refresh(blocked);
        get('copy').disabled = get('save').disabled = blocked || !preview.value || checking;
        get('clear').disabled = stale || (!invalidDraft && !previous && !hasInput(draft));
        if (hypothesis) hypothesis.disabled = blocked || !!draft.intent.trim();
        if (suggest) suggest.disabled = blocked || suggesting || !draft.target.trim() ||
            (!experiment.featureKey && !draft.intent.trim());
    }

    function renderReview(blocked, complete) {
        const findings = blocked ? [] : reviewDraft(draft, groups, experiment.featureKey);
        const recommendations = findings.filter(finding => !finding.conflict).length;
        const conflict = findings.length > recommendations;
        const pending = conflict && !ack.checked;
        const list = get('findings');
        get('quality').hidden = blocked;
        get('ack-label').hidden = !conflict;
        const result = pending ? '충돌 확인 필요' : recommendations ? '검토 권장 ' + recommendations + '건' :
            !complete ? '필수 항목 작성 중' : conflict ? '충돌 확인 완료' : '기본 검사 통과';
        get('quality-count').textContent = result;
        list.replaceChildren();
        let firstWarning;
        for (const finding of findings) {
            const item = browser.document.createElement('li');
            item.dataset.conflict = !!finding.conflict && pending;
            const button = browser.document.createElement('button');
            if (!finding.conflict) firstWarning ??= button;
            button.type = 'button';
            button.textContent = finding.text;
            button.addEventListener('click', () => focusField(
                typeof finding.field === 'number' ? rows[finding.field].input : get(finding.field)));
            item.append(button);
            list.append(item);
        }
        if (checklistDraft) {
            const definition = complete ? '화면 정의 완료' : '화면 정의 미완료';
            checklistDraft.textContent = blocked ? '실험 변경 확인 필요' : definition + ' · ' + result;
        }
        return {pending, firstWarning, recommendations};
    }

    function render(changedRow) {
        const {required, count, missing, ready: complete} = briefProgress(experiment, draft);
        const blocked = stale || !!previous;
        const {pending, firstWarning, recommendations} = renderReview(blocked, complete);
        const ready = complete && !pending;
        compare();
        get('screen').textContent = draft.target.trim() || '미입력';
        get('meter').max = rows.length;
        get('meter').value = blocked ? 0 : count;
        const label = blocked ? '실험 설정 확인 필요' :
            count + '/' + rows.length + (required ? '개 작성' : '개 설정') + (ready ? ' · 준비 완료' : '');
        if (get('progress').textContent !== label) get('progress').textContent = label;
        next.hidden = !blocked && ready && !firstWarning;
        let destination;
        if (blocked) {
            next.textContent = '변경 내용 보기';
            destination = conflict;
        } else if (!draft.target.trim()) {
            next.textContent = '대상 화면 입력하기';
            destination = target;
        } else if (missing >= 0) {
            const item = draft.items[missing];
            next.textContent = item.name + (item.review ? ' 문구 확인하기' : ' 화면 입력하기');
            destination = rows[missing].input;
        } else if (pending) {
            next.textContent = '설정 충돌 확인하기';
            destination = ack;
        } else if (firstWarning) {
            next.textContent = '검토 권장 ' + recommendations + '건';
            destination = firstWarning;
        }
        next.onclick = destination ? () => focusField(destination) : null;
        rows.forEach((row, i) => {
            if (changedRow && row !== changedRow) return;
            const item = draft.items[i];
            row.review.hidden = !item.review;
            row.state.textContent = item.review ? '확인 필요' : item.ai ? 'AI 반영' :
                item.text.trim() ? '작성 완료' : required ? '입력 필요' : '설정값 사용';
            row.history.hidden = !item.history.length;
            row.history.querySelector('span').textContent = item.history.at(-1)?.text || '빈 문구';
            if (row.proposal) {
                const button = row.proposal.querySelector('button');
                button.textContent = item.text.trim() ? '기존 문구 교체' : '제안 반영';
                button.setAttribute('aria-label', item.name + ' 화면 ' + button.textContent);
            }
        });
        preview.value = ready && !blocked ? buildPrompt(experiment, draft) : '';
        updateButtons();
    }

    ack.addEventListener('change', () => {
        revision++;
        status.textContent = '';
        render();
    });

    function changed({row, reviewInputChanged = true} = {}) {
        if (stale || previous) return;
        if (reviewInputChanged) aiReview?.invalidate();
        ack.checked = false;
        invalidDraft = false;
        revision++;
        status.textContent = '';
        storeDraft();
        render(row);
    }

    function fillFields() {
        target.value = draft.target;
        intent.value = draft.intent;
        framework.value = draft.framework;
        rows.forEach((row, i) => { row.input.value = draft.items[i].text; });
    }

    function resetSuggestions() {
        contextRevision++;
        if (!suggest) return;
        notice.textContent = '';
        rows.forEach(({proposal}) => {
            proposal.hidden = true;
            proposal.querySelector('span').textContent = '';
        });
    }

    function onContextChange() {
        resetSuggestions();
        changeContext(draft, target.value, intent.value);
        changed();
    }
    target.addEventListener('input', onContextChange);
    intent.addEventListener('input', onContextChange);
    framework.addEventListener('input', () => {
        draft.framework = framework.value;
        changed({reviewInputChanged: false});
    });
    hypothesis?.addEventListener('click', () => {
        intent.value = hypothesis.dataset.text;
        onContextChange();
        intent.focus();
    });
    rows.forEach((row, i) => {
        row.input.addEventListener('input', () => {
            const item = draft.items[i];
            item.text = row.input.value;
            if (!item.text.trim()) item.ai = item.review = false;
            changed({row});
        });
        row.review.querySelector('button').addEventListener('click', () => {
            draft.items[i].review = false;
            changed({row, reviewInputChanged: false});
            row.input.focus();
        });
        row.history.querySelector('button').addEventListener('click', () => {
            undoSuggestion(draft.items[i]);
            row.input.value = draft.items[i].text;
            changed({row});
            row.input.focus();
        });
        row.proposal?.querySelector('button').addEventListener('click', () => {
            applySuggestion(draft.items[i], row.proposal.querySelector('span').textContent);
            row.input.value = draft.items[i].text;
            row.proposal.hidden = true;
            if (rows.every(r => r.proposal.hidden)) notice.textContent = '모든 제안을 반영했습니다. 문구를 검토하고 수정하세요.';
            changed({row});
            row.input.focus();
        });
    });

    function resume() {
        previous = null;
        conflict.hidden = true;
        original.value = '';
        get('comparison').textContent = '';
        get('recovery-status').textContent = '';
        get('fields').disabled = false;
        resetSuggestions();
        fillFields();
        changed();
        focusField(target);
    }
    get('clear').addEventListener('click', () => {
        if (!browser.confirm('저장된 초안과 문구 변경 기록을 지울까요?')) return;
        draft = newDraft(experiment, version);
        resume();
    });
    get('import').addEventListener('click', () => {
        importMatching(draft, previous);
        resume();
    });
    get('reload').addEventListener('click', () => browser.location.reload());
    get('recover').addEventListener('click', () => copyText(browser, original, get('recovery-status'), '입력 내용만 복사했습니다.'));

    async function request(url, fields) {
        const response = await browser.fetch(url, {
            method: 'POST', redirect: 'error', cache: 'no-store',
            headers: {'Accept': 'application/json', 'X-CSRF-TOKEN': csrf},
            body: new URLSearchParams({editVersion: version, ...fields}),
            signal: AbortSignal.timeout(30000)
        });
        // A conflict invalidates the entire rendered page, even if the user edited while waiting.
        if (!stale && (response.status === 409 || response.status === 404)) {
            stale = true;
            showConflict();
            render();
            focusField(conflict);
        }
        return response;
    }

    suggest?.addEventListener('click', async () => {
        if (suggest.disabled) return;
        const requested = contextRevision;
        suggesting = true;
        updateButtons();
        notice.textContent = '변형별 화면을 제안하는 중입니다…';
        try {
            const response = await request(suggest.dataset.url, {screen: draft.target.trim(), intent: draft.intent.trim()});
            if (!response.ok) throw new Error();
            const choices = await response.json();
            if (requested !== contextRevision) return;
            if (!Array.isArray(choices) || choices.length !== rows.length ||
                choices.some(value => typeof value !== 'string' || !value.trim() || value.length > 240)) throw new Error();
            rows.forEach(({proposal}, i) => {
                proposal.querySelector('span').textContent = choices[i];
                proposal.hidden = false;
            });
            notice.textContent = '각 화면 아래의 제안을 검토한 뒤 필요한 문구만 반영하세요.';
        } catch {
            if (requested === contextRevision) notice.textContent = rows.some(row => !row.proposal.hidden)
                ? '새 제안을 받지 못해 이전 제안을 유지했습니다.' : '제안을 받지 못했습니다. 직접 작성하거나 다시 시도하세요.';
        } finally {
            suggesting = false;
            updateButtons();
        }
    });

    async function exportBrief(download) {
        if (checking || stale || previous || !preview.value) return;
        const requested = revision;
        checking = true;
        updateButtons();
        status.textContent = '최신 실험 설정을 확인하고 있습니다…';
        try {
            const response = await request(versionUrl, {});
            if (stale || requested !== revision) return;
            if (response.status !== 204) throw new Error();
            if (download) {
                downloadMarkdown(preview.value);
                status.textContent = 'Markdown 파일 다운로드를 시작했습니다.';
            } else {
                await copyText(browser, preview, status, '복사했습니다. 대상 프로젝트를 연 AI 개발 도구에 붙여 넣으세요.');
            }
        } catch {
            if (!stale && requested === revision) status.textContent = '실험 버전을 확인하지 못했습니다. 로그인과 연결 상태를 확인한 후 다시 시도하세요.';
        } finally {
            checking = false;
            updateButtons();
        }
    }
    get('copy').addEventListener('click', () => exportBrief(false));
    get('save').addEventListener('click', () => exportBrief(true));
    restore();
    fillFields();
    render();
}

function focusField(field) {
    field.focus({preventScroll: true});
    field.scrollIntoView({block: 'center'});
}

async function copyText(browser, field, status, success) {
    const text = field.value;
    try {
        await browser.navigator.clipboard.writeText(text);
        if (field.value === text) status.textContent = success;
    } catch {
        if (field.value !== text) return;
        const details = field.closest('details');
        if (details) details.open = true;
        focusField(field);
        field.select();
        status.textContent = '선택한 내용을 길게 눌러 복사하거나 Ctrl+C 또는 Command+C를 누르세요.';
    }
}

function downloadMarkdown(text) {
    const link = document.createElement('a');
    link.href = URL.createObjectURL(new Blob([text], {type: 'text/markdown;charset=utf-8'}));
    link.download = 'prism-frontend.md';
    link.click();
    setTimeout(() => URL.revokeObjectURL(link.href), 1000);
}
