(() => {
    const root = document.getElementById('visual-editor');
    if (!root) return;
    const get = selector => root.querySelector(selector);
    const catalog = new Map([...get('#ve-catalog').content.querySelectorAll('option')].map(option => [
        option.value, {label: option.text, limit: Number(option.dataset.limit)}
    ]));
    const sides = [...root.querySelectorAll('.ve-side')];
    const tools = get('#ve-tools');
    const reset = get('#ve-reset');
    const baselines = new Map();
    let initial;
    const labels = {
        tone: {indigo: '인디고', teal: '청록', orange: '오렌지'},
        size: {small: '작게', medium: '보통', large: '크게'},
        layout: {standard: '기본', compact: '간결하게', wide: '넓게'},
        showBanner: {true: '켜짐', false: '꺼짐'}
    };
    const describe = (slot, value) => labels[slot]?.[value] ?? value;
    let items = [], pair = [], slots = [], active = 1, selected, source, locked;
    let currentKey;
    const current = () => items.find(item => item.row === pair[active]);

    function validateInput(input) {
        const limit = catalog.get(input.dataset.visual)?.limit;
        if (!limit || input.tagName === 'SELECT') return;
        input.maxLength = limit;
        const check = () => input.setCustomValidity(
            !input.value.trim() || input.value.length > limit || /[<>\p{Cc}\p{Cf}\p{Cs}\p{Zl}\p{Zp}]/u.test(input.value)
                ? '태그와 제어 문자 없이 1–' + limit + '자로 입력하세요.' : '');
        input.addEventListener('input', check);
        check();
    }

    function selectSlot(side, slot) {
        if (locked) return;
        active = side;
        selected = slot;
        render();
        get('#ve-input').focus();
    }

    function configure(fields) {
        slots = Object.entries(fields).filter(([, field]) => catalog.has(field.visual))
            .map(([key, field]) => ({key, id: field.visual, fallback: field.default}));
        selected = slots[0]?.id;
        tools.replaceChildren();
        for (const {id} of slots) {
            const button = document.createElement('button');
            button.type = 'button';
            button.dataset.tool = id;
            button.textContent = catalog.get(id).label;
            button.addEventListener('click', () => selectSlot(active, id));
            tools.append(button);
        }
    }

    // The existing variant form owns all submitted values, including fields outside this editor.
    function sync(key, fields, rows, disabled) {
        if (key !== currentKey) {
            configure(fields);
            currentKey = key;
            if (!baselines.has(key)) baselines.set(key, new WeakMap());
            initial = baselines.get(key);
            active = 1;
            pair = [];
        }
        locked = disabled;
        if (!slots.length || !rows.length) {
            root.hidden = true;
            return;
        }
        items = rows.map((row, index) => {
            const inputs = Object.fromEntries([...row.querySelectorAll('[data-visual]')].map(input => [input.dataset.visual, input]));
            const values = Object.fromEntries(slots.map(({id}) => [id, inputs[id]?.value]));
            const name = row.querySelector('input[name$=".name"]').value.trim() || '변형 ' + (index + 1);
            return {row, inputs, values, name, weight: row.querySelector('.variant-weight').value};
        });
        if (items.some(item => slots.some(({id}) => item.values[id] === undefined))) {
            root.hidden = true;
            return;
        }
        for (const {row, values} of items) {
            if (!initial.has(row)) initial.set(row, values);
        }
        render();
    }

    // A keystroke only affects one variant. Keep the menus and other variant controls intact.
    function updateField(input) {
        if (root.hidden || locked) return;
        const row = input.closest('.variant-item');
        const item = items.find(candidate => candidate.row === row);
        if (!item) return;
        item.values = Object.fromEntries(slots.map(({id}) => [id, item.inputs[id].value]));
        const index = pair.indexOf(row);
        if (index < 0) return;
        renderScreen(sides[index], item, index);
        if (active === index) renderInspector();
        renderDiff(pair.map(side => items.find(candidate => candidate.row === side)));
    }

    function renderScreen(side, item, index) {
        const {values, name, weight} = item;
        const screen = side.querySelector('.ve-screen');
        const edit = side.querySelector('.ve-edit');
        side.classList.toggle('is-active', !locked && index === active);
        side.querySelector('.ve-weight').textContent = (weight || '0') + '%';
        edit.hidden = locked;
        edit.textContent = index === active ? '편집 중' : '편집';
        edit.setAttribute('aria-label', name + ' 편집');
        edit.setAttribute('aria-pressed', String(index === active));
        screen.dataset.tone = values.tone || 'indigo';
        screen.dataset.size = values.size || 'medium';
        screen.dataset.layout = values.layout || 'standard';
        for (const part of screen.querySelectorAll('[data-part]')) {
            const id = part.dataset.part;
            const connected = Object.hasOwn(values, id);
            const target = !connected && id === 'banner' ? 'showBanner' : id;
            part.hidden = id === 'banner' ? values.showBanner === 'false' || !(connected || values.showBanner)
                : id === 'description' && !connected;
            part.disabled = locked || !Object.hasOwn(values, target);
            part.classList.toggle('is-selected', !part.disabled && index === active && selected === target);
            const text = values[id] ?? {heading: '주문 요약', button: '모의 결제', banner: '안내 배너'}[id];
            part.textContent = (id === 'button' ? 'USD 32.50 · ' : '') + (text || '문구 입력');
            part.setAttribute('aria-label', name + ' · ' + catalog.get(target).label + ' · ' + part.textContent);
            part.onclick = () => selectSlot(index, target);
        }
    }

    function renderInspector() {
        get('#ve-inspector').hidden = locked;
        if (locked) return;
        const {name, inputs, row, values} = current();
        const {label, limit} = catalog.get(selected);
        const slot = slots.find(slot => slot.id === selected);
        get('#ve-target').textContent = name + ' 편집';
        reset.disabled = slots.every(({id}) => initial.get(row)[id] === values[id]);
        for (const tool of tools.children) tool.setAttribute('aria-pressed', String(tool.dataset.tool === selected));
        get('#ve-label').textContent = label;
        const input = inputs[selected];
        if (input !== source) {
            source = input;
            const editor = input.cloneNode(true);
            editor.id = 've-input';
            editor.setAttribute('aria-describedby', 've-feedback');
            for (const option of editor.options || []) option.text = describe(selected, option.value);
            editor.addEventListener('input', () => {
                input.value = editor.value;
                input.dispatchEvent(new Event('input', {bubbles: true}));
            });
            get('#ve-control').replaceChildren(editor);
        }
        const editor = get('#ve-input');
        if (editor.value !== input.value) editor.value = input.value;
        editor.setAttribute('aria-invalid', String(!input.validity.valid));
        get('#ve-length').textContent = limit ? input.value.length + ' / ' + limit : '';
        get('#ve-feedback').textContent = input.validationMessage || (selected === 'banner' && values.showBanner === 'false'
            ? '배너 표시를 켜면 문구가 보입니다.' : slot.key + ' · 실험 저장 시 반영됩니다.');
    }

    function renderDiff([left, right]) {
        const changes = right ? slots.filter(({id}) => left.values[id] !== right.values[id]) : [];
        const hiddenBanner = left.values.showBanner === 'false' && right?.values.showBanner === 'false' &&
            left.values.banner !== right.values.banner;
        const count = changes.length - Number(hiddenBanner);
        get('#ve-count').textContent = !right ? '단일 변형' : count ? count + '개 항목 다름'
            : hiddenBanner ? '표시 동일 · 숨긴 문구 다름' : '화면 설정 동일';
        get('#ve-changes').hidden = !changes.length;
        const diff = get('#ve-diff');
        diff.replaceChildren();
        for (const {id} of changes) {
            const line = document.createElement('div');
            const label = hiddenBanner && id === 'banner' ? '배너 문구 (숨김)' : catalog.get(id).label;
            for (const value of [label, describe(id, left.values[id]), '→', describe(id, right.values[id])]) {
                const cell = document.createElement('span');
                cell.textContent = value;
                line.append(cell);
            }
            diff.append(line);
        }
    }

    function render() {
        const rows = items.map(item => item.row);
        if (!rows.includes(pair[0])) pair[0] = rows.find(row => row !== pair[1]) || rows[0];
        if (!rows.includes(pair[1]) || pair[1] === pair[0]) pair[1] = rows.find(row => row !== pair[0]);
        if (!pair[1]) active = 0;
        root.hidden = false;
        get('#ve-guide').textContent = locked ? '저장된 화면 설정입니다. 비교할 변형을 선택하세요.'
            : '화면의 문구를 선택하거나 아래 도구로 수정하세요. 되돌리기는 이 화면에서 편집을 시작한 값으로 복구합니다.';
        const visible = pair.map(row => items[rows.indexOf(row)]);
        sides.forEach((side, index) => {
            side.hidden = !visible[index];
            if (side.hidden) return;
            const menu = side.querySelector('select');
            menu.disabled = items.length < 3;
            if (menu.length !== items.length) {
                menu.replaceChildren(...items.map((item, i) => new Option(item.name, String(i))));
            }
            items.forEach((item, i) => {
                if (menu.options[i].text !== item.name) menu.options[i].text = item.name;
                menu.options[i].disabled = item.row === pair[1 - index];
            });
            menu.selectedIndex = rows.indexOf(pair[index]);
            renderScreen(side, visible[index], index);
        });
        renderInspector();
        renderDiff(visible);
    }

    sides.forEach((side, index) => {
        side.querySelector('select').addEventListener('change', event => {
            pair[index] = items[event.target.selectedIndex].row;
            active = index;
            render();
        });
        side.querySelector('.ve-edit').addEventListener('click', () => selectSlot(index, selected));
    });
    reset.addEventListener('click', () => {
        if (locked) return;
        const {row, inputs} = current();
        // Refresh each control's validation and bubble only once after the complete restore.
        slots.forEach(({id}, index) => {
            inputs[id].value = initial.get(row)[id];
            inputs[id].dispatchEvent(new Event('input', {bubbles: index === slots.length - 1}));
        });
        get('#ve-feedback').textContent = current().name + ' 화면 설정을 되돌렸습니다.';
    });

    const saved = get('#ve-saved');
    if (!saved) {
        window.PrismVisualEditor = {sync, updateField, validateInput};
        return;
    }
    locked = true;
    configure(JSON.parse(saved.dataset.parameters));
    items = [...saved.content.children].map(row => {
        const data = JSON.parse(row.dataset.values || '{}');
        const values = Object.fromEntries(slots.map(({id, key, fallback}) => [id, String(data[key] ?? fallback)]));
        return {row, values, name: row.dataset.name, weight: row.dataset.weight};
    });
    if (slots.length && items.length) render();
})();
