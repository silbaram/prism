import {color, count, percent, change, signed, basisLabel} from './conversion-series.mjs';

function setup(panel) {
    // Reuse the report's ordered groups and drill-down URLs, including saved funnel filters.
    const groups = Array.from(document.querySelectorAll('[data-funnel-group]'), (group, index) => {
        const ink = color(index);
        group.style.setProperty('--variant-color', ink);
        const stages = Array.from(group.querySelectorAll('[data-users]'), row => ({
            name: row.querySelector('[data-step-name]').textContent,
            users: Number(row.dataset.users),
            first: row.dataset.first == null ? null : Number(row.dataset.first),
            previous: row.dataset.previous == null ? null : Number(row.dataset.previous),
            reached: row.querySelector('[data-reached]').href,
            missing: row.querySelector('[data-missing]')?.href
        }));
        return {name: group.querySelector('h3').textContent, control: group.dataset.control === 'true', ink, stages};
    });
    if (!groups.length) return;
    const control = groups.find(group => group.control);
    const buttons = panel.querySelectorAll('button[data-base]');
    const list = panel.querySelector('.prism-funnel-steps');
    const template = panel.querySelector('template');
    const note = panel.querySelector('.prism-funnel-note');

    note.textContent = basisLabel(control?.name, panel.dataset.planned === 'true') +
        ' · 도달 인원과 이탈 인원을 누르면 사용자 목록을 볼 수 있습니다.';

    // Changing the denominator only affects rates and differences, never the drill-down cohort.
    const comparisons = [];
    groups[0].stages.forEach(({name}, i) => {
        const step = document.createElement('div');
        const title = document.createElement('h4');
        title.textContent = name;
        step.append(title);
        for (const group of groups) {
            const stage = group.stages[i];
            const row = template.content.firstElementChild.cloneNode(true);
            row.style.setProperty('--variant-color', group.ink);
            row.querySelector('.prism-variant-tag').textContent = group.name;
            const reached = row.querySelector('.prism-reached');
            reached.href = stage.reached;
            reached.textContent = count(stage.users) + '명';
            reached.setAttribute('aria-label', group.name + ' · ' + name + ' 도달 ' + reached.textContent);

            const lost = row.querySelector('.prism-lost');
            if (i > 0 && stage.previous != null) {
                const prior = group.stages[i - 1];
                const users = prior.users - stage.users;
                lost.href = prior.missing;
                lost.textContent = '이탈 ' + count(users) + '명 · ' + percent(users / prior.users * 100);
                lost.setAttribute('aria-label', group.name + ' · ' + prior.name + ' → ' + name + ' ' + lost.textContent);
            } else {
                lost.textContent = i ? '이탈률 미측정' : '시작 단계';
            }

            const bar = row.querySelector('progress');
            const label = row.querySelector('.prism-funnel-rate');
            const gap = row.querySelector('.prism-gap');
            gap.toggleAttribute('data-reference', group.control);
            comparisons.push(base => {
                const key = i === 0 ? 'first' : base;
                const rate = stage[key];
                bar.value = rate ?? 0;
                bar.classList.toggle('unmeasured', rate == null);
                label.textContent = percent(rate);
                const reference = control?.stages[i][key];
                gap.textContent = group.control ? '대조군' : signed(change(rate, reference).points, '%p');
            });
            step.append(row);
        }
        list.append(step);
    });

    function draw(base) {
        buttons.forEach(button => button.setAttribute('aria-pressed', String(button.dataset.base === base)));
        comparisons.forEach(update => update(base));
    }
    buttons.forEach(button => button.addEventListener('click', () => draw(button.dataset.base)));
    draw('first');
    panel.hidden = false;
}

const panel = document.getElementById('funnel-comparison');
if (panel) setup(panel);
