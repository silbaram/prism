(() => {
    const byId = id => document.getElementById(id);
    const requestForm = byId('designDraftForm');
    if (!requestForm) return;

    const idea = byId('design-draft-idea');
    const keyword = byId('design-draft-keyword');
    const feature = byId('design-draft-feature');
    const featureSettings = byId('design-draft-variant-settings');
    const featureValues = byId('design-draft-variant-values');
    const treatment = byId('design-draft-variant');
    const count = byId('design-draft-count');
    const status = byId('design-draft-status');
    const result = byId('design-draft-result');
    const hypothesis = byId('design-draft-hypothesis');
    const useHypothesis = byId('design-draft-use-hypothesis');
    const hypothesisHelp = byId('design-draft-hypothesis-help');
    const goal = byId('design-draft-goal');
    const goalHelp = byId('design-draft-goal-help');
    const eventStatus = byId('design-draft-event-status');
    const guards = byId('design-draft-guardrails');
    const guardHelp = byId('design-draft-guardrail-help');
    const generate = requestForm.querySelector('[type="submit"]');
    const apply = byId('design-draft-apply');
    const selection = byId('design-draft-selection');
    const applyError = byId('design-draft-apply-error');
    const experimentForm = byId('experimentForm');
    const description = byId('experiment-description');
    const experimentGoal = byId('goalEventName');
    const experimentGuards = byId('guardrailEvents');
    const variants = byId('variantsContainer');
    const experimentFeature = byId('experiment-feature');
    const saveSample = experimentForm.querySelector('[data-save-sample-design]');
    const saveHelp = byId('design-draft-save-help');

    const sourceMessages = {
        AI_ASSISTED: 'AI가 작성한 초안입니다.',
        CONFIGURATION_ERROR: '서버의 AI 제공자와 API 주소를 확인하세요. 이벤트 후보는 직접 선택할 수 있습니다.',
        MODEL_UNAVAILABLE: 'AI 초안을 준비하지 못했습니다. 아이디어와 카탈로그 후보로 계속할 수 있습니다.',
        LOCAL: '카탈로그에서 목표 이벤트를 선택할 수 있습니다.'
    };
    let draft;
    let treatmentRows = [];
    let generatedFor;
    let requestInProgress = false;
    let sampleRequested = !saveSample.hidden;

    function setStatus(message, tone) {
        status.dataset.tone = tone;
        status.textContent = message;
    }

    function statusTags(event) {
        return [
            [event.registered ? '등록됨' : '미등록', event.registered],
            [event.collected ? '수집 확인' : '수집 미확인', event.collected]
        ].map(([label, confirmed]) => {
            const tag = document.createElement('span');
            tag.className = confirmed ? 'prism-event-tag prism-event-tag-confirmed' : 'prism-event-tag';
            tag.textContent = label;
            return tag;
        });
    }

    function selectedGuardrails() {
        return Array.from(guards.querySelectorAll('input:checked'), input => input.value);
    }

    function compositionChanged() {
        return idea.value !== generatedFor.idea || keyword.value !== generatedFor.keyword ||
            (feature?.value || '') !== generatedFor.featureKey;
    }

    function refreshReview() {
        if (!draft) return;
        const selected = draft.candidates.find(event => event.name === goal.value) || draft.goal;
        eventStatus.hidden = !selected;
        if (selected) {
            const name = document.createElement('code');
            name.textContent = selected.name;
            const prefix = document.createElement('strong');
            prefix.textContent = goal.value ? '반영할 목표' : 'AI 제안';
            eventStatus.replaceChildren(prefix, name, ...statusTags(selected));
        }
        hypothesisHelp.textContent = description.value.trim()
            ? '선택하면 현재 작성한 설명을 이 가설로 바꿉니다.'
            : '선택하면 기본 정보의 설명에 가설을 입력합니다.';
        const guardCount = selectedGuardrails().length;
        const message = [
            useHypothesis.checked && '가설',
            goal.value && '목표 이벤트',
            guardCount > 0 && `가드레일 ${guardCount}개`,
            treatment.value && '변형 설정'
        ].filter(Boolean).join(' · ');
        const stale = compositionChanged();
        const summary = stale ? '초안 요청 조건이 바뀌었습니다. 새 초안을 먼저 만드세요.'
            : message ? `반영 예정 · ${message}` : '반영할 항목을 선택하세요.';
        if (selection.textContent !== summary) selection.textContent = summary;
        apply.disabled = requestInProgress || stale || !message || (useHypothesis.checked && !hypothesis.value.trim());
        applyError.textContent = useHypothesis.checked && !hypothesis.value.trim() ? '반영할 가설을 입력하세요.' : '';
    }

    function showDraft(next, submitted) {
        draft = next;
        generatedFor = submitted;
        hypothesis.value = draft.hypothesis;
        useHypothesis.checked = false;
        goal.replaceChildren(new Option('현재 목표 유지', ''));
        for (const candidate of draft.candidates) {
            const prefix = candidate.name === draft.goal?.name ? 'AI 제안 · ' : '';
            goal.add(new Option(prefix + candidate.name, candidate.name));
        }
        goal.disabled = draft.candidates.length === 0;
        const hint = draft.candidates.length === 0
            ? '일치하는 후보가 없습니다. 검색어를 바꾸거나 기본 정보에서 목표를 입력하세요.'
            : '현재 목표를 유지하거나 후보 중 하나를 선택하세요.';
        goalHelp.textContent = draft.moreCandidates ? hint + ' 검색어로 후보를 좁힐 수 있습니다.' : hint;

        guards.replaceChildren();
        for (const event of draft.guardrails) {
            const row = document.createElement('label');
            row.className = 'prism-draft-choice';
            const input = document.createElement('input');
            input.type = 'checkbox';
            input.className = 'form-check-input';
            input.value = event.name;
            const name = document.createElement('code');
            name.textContent = event.name;
            const text = document.createElement('span');
            text.append(name, ...statusTags(event));
            row.append(input, text);
            guards.append(row);
        }
        guardHelp.textContent = draft.guardrails.length ? '선택한 후보를 기존 가드레일에 추가합니다.'
            : '추천 가드레일이 없습니다. 기본 정보에서 직접 추가할 수 있습니다.';
        showFeatureSuggestion();
        result.hidden = false;
        byId('design-draft-result-title').focus();
    }

    function updateTreatmentOptions(preserve = true) {
        const selected = preserve && treatment.value ? treatmentRows[Number(treatment.value)] : null;
        treatmentRows = Array.from(variants.querySelectorAll('.variant-item'));
        treatment.replaceChildren(new Option('변형 설정 유지', ''));
        treatmentRows.forEach((row, index) => {
            const name = row.querySelector('input[type="text"]').value.trim() || `변형 ${index + 1}`;
            treatment.add(new Option(name, String(index), false, row === selected));
        });
    }

    function showFeatureSuggestion() {
        const suggestion = draft.variantSettings;
        featureSettings.hidden = !suggestion;
        treatment.replaceChildren();
        featureValues.replaceChildren();
        if (!suggestion) return;
        for (const [key, value] of Object.entries(suggestion.values)) {
            const item = document.createElement('div');
            const term = document.createElement('dt');
            term.textContent = key;
            const definition = document.createElement('dd');
            definition.textContent = typeof value === 'string' ? value || '빈 문자열' : JSON.stringify(value);
            item.append(term, definition);
            featureValues.append(item);
        }
        updateTreatmentOptions(false);
    }

    function refreshSampleAction() {
        if (!sampleRequested) return;
        saveSample.hidden = false;
        const positiveVariants = Array.from(variants.querySelectorAll('.variant-weight'))
            .filter(weight => weight.valueAsNumber > 0).length;
        const hasHypothesis = !!description.value.trim();
        saveSample.disabled = !hasHypothesis || positiveVariants !== 2;
        saveHelp.textContent = !hasHypothesis ? '설명에 가설을 입력하면 표본 설계로 이어갈 수 있습니다.'
            : positiveVariants !== 2 ? '비중이 0%보다 큰 변형을 두 개로 설정하면 표본 설계로 이동할 수 있습니다.'
            : '표본 설계로 이동하면 가설을 가져와 필요한 표본 수와 기간을 계산할 수 있습니다.';
    }

    function updateIdea() {
        count.textContent = `${idea.value.length} / ${idea.maxLength}`;
        idea.setCustomValidity(idea.value.trim() ? '' : '실험 아이디어를 입력하세요.');
    }

    idea.addEventListener('input', updateIdea);
    requestForm.addEventListener('input', refreshReview);
    result.addEventListener('input', refreshReview);
    experimentForm.addEventListener('input', event => {
        if (draft?.variantSettings && event.target.matches('#variantsContainer .variant-item input[type="text"]')) {
            updateTreatmentOptions();
        }
        if (event.target === description || event.target === experimentFeature) refreshReview();
        if (event.target === description || event.target.classList.contains('variant-weight')) refreshSampleAction();
    });
    new MutationObserver(() => {
        refreshSampleAction();
        if (draft?.variantSettings) {
            updateTreatmentOptions();
            refreshReview();
        }
    }).observe(variants, {childList: true});

    requestForm.addEventListener('submit', async event => {
        event.preventDefault();
        if (requestInProgress) return;
        const body = new URLSearchParams(new FormData(requestForm));
        const submitted = {idea: idea.value, keyword: keyword.value, featureKey: feature?.value || ''};
        requestInProgress = true;
        generate.disabled = true;
        generate.textContent = generate.dataset.busyLabel;
        requestForm.setAttribute('aria-busy', 'true');
        setStatus('아이디어와 이벤트 후보를 확인하고 있습니다.', 'working');
        refreshReview();
        try {
            const response = await fetch(requestForm.action, {
                method: 'POST',
                headers: {'Accept': 'application/json'},
                body
            });
            if (response.redirected || response.status === 401 || response.status === 403) {
                setStatus('세션과 권한을 확인한 뒤 다시 시도하세요.', 'error');
                return;
            }
            const next = await response.json();
            if (!response.ok) {
                setStatus(response.status === 400 && next.message
                    ? next.message : '초안 요청을 처리할 수 없습니다. 다시 시도하세요.', 'error');
                return;
            }
            setStatus(sourceMessages[next.source], ['CONFIGURATION_ERROR', 'MODEL_UNAVAILABLE'].includes(next.source) ? 'caution' : 'ready');
            showDraft(next, submitted);
        } catch {
            setStatus('초안을 불러오지 못했습니다. 다시 시도하세요.', 'error');
        } finally {
            requestInProgress = false;
            generate.disabled = false;
            generate.textContent = generate.dataset.idleLabel;
            requestForm.removeAttribute('aria-busy');
            refreshReview();
        }
    });

    apply.addEventListener('click', () => {
        const suggestion = treatment.value ? draft.variantSettings : null;
        const target = suggestion ? treatmentRows[Number(treatment.value)]?.querySelector('[data-settings-value]') : null;
        if (suggestion && (!target || (experimentFeature.value && experimentFeature.value !== suggestion.featureKey))) {
            applyError.textContent = '변형 그룹에서 제안과 같은 기능 키를 선택한 후 다시 반영하세요.';
            return;
        }
        let originalSettings;
        if (target) {
            try {
                originalSettings = JSON.parse(target.value || '{}');
                if (!originalSettings || Array.isArray(originalSettings) || typeof originalSettings !== 'object') throw new Error();
            } catch {
                applyError.textContent = '먼저 변형의 기존 설정을 확인하세요.';
                return;
            }
        }
        const selectedGuards = selectedGuardrails();
        const nextGoal = goal.value || experimentGoal.value;
        const guardrailNames = new Set(experimentGuards.value.split(/\r?\n/).filter(name => name.trim()));
        selectedGuards.forEach(name => guardrailNames.add(name));
        if (guardrailNames.has(nextGoal)) {
            applyError.textContent = '목표와 가드레일에는 서로 다른 이벤트를 지정하세요.';
            return;
        }
        if (guardrailNames.size > 20) {
            applyError.textContent = '가드레일은 최대 20개입니다. 기존 항목이나 선택을 줄이세요.';
            return;
        }

        const appliedItems = [];
        if (useHypothesis.checked) {
            description.value = hypothesis.value.trim();
            sampleRequested = true;
            appliedItems.push('가설');
            useHypothesis.checked = false;
        }
        if (goal.value) {
            experimentGoal.value = goal.value;
            appliedItems.push(`목표 ${goal.value}`);
            goal.value = '';
        }
        if (selectedGuards.length) {
            experimentGuards.value = [...guardrailNames].join('\n');
            experimentGuards.closest('details').open = true;
            appliedItems.push(`가드레일 ${selectedGuards.join(', ')}`);
            guards.querySelectorAll('input:checked').forEach(input => { input.checked = false; });
        }
        if (suggestion && target) {
            if (!experimentFeature.value) {
                experimentFeature.value = suggestion.featureKey;
                experimentFeature.dispatchEvent(new Event('change', {bubbles: true}));
            }
            target.value = JSON.stringify({...originalSettings, ...suggestion.values});
            target.dispatchEvent(new Event('change', {bubbles: true}));
            appliedItems.push(`변형 설정 ${treatment.selectedOptions[0].text}`);
            treatment.value = '';
        }
        refreshSampleAction();
        refreshReview();
        byId('design-draft-applied-items').textContent = appliedItems.join(' · ');
        const receipt = byId('design-draft-applied');
        receipt.hidden = false;
        receipt.focus();
    });

    updateIdea();
    refreshSampleAction();
})();
