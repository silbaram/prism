(() => {
    const comparison = document.querySelector('[data-flow-comparison]');
    if (!comparison) return;

    const redraws = [];
    const orientations = comparison.querySelectorAll('[data-flow-orientation]');
    for (const control of orientations) {
        control.addEventListener('click', () => {
            comparison.dataset.flowLayout = control.dataset.flowOrientation;
            for (const button of orientations) {
                button.setAttribute('aria-pressed', String(button === control));
            }
            for (const redraw of redraws) redraw();
        });
    }

    const movements = Array.from(comparison.querySelectorAll('template[data-flow-movement]'));
    const visits = new Map(Array.from(comparison.querySelectorAll('template[data-flow-visit]'), item => [item.dataset.flowVisit, item]));
    function visitDetails(ids) {
        return ids.split(',').map(id => visits.get(id).content.cloneNode(true));
    }
    for (const panel of comparison.querySelectorAll('[data-session-flow]')) {
        const surface = panel.querySelector('[data-flow-surface]');
        if (!surface) continue;
        const scroller = surface.parentElement;
        const scrollHint = panel.querySelector('[data-flow-scroll-hint]');
        const canvas = panel.querySelector('[data-flow-canvas]');
        const context = canvas.getContext('2d');
        const nodes = new Map(Array.from(panel.querySelectorAll('[data-flow-node]'), node => [node.dataset.flowNode, node]));
        const edges = Array.from(panel.querySelectorAll('[data-flow-from]'), item => ({
            from: nodes.get(item.dataset.flowFrom),
            to: nodes.get(item.dataset.flowTo),
            sessions: Number(item.dataset.flowCount)
        }));
        const maxSessions = Number(panel.dataset.flowScale);
        const selection = panel.querySelector('[data-flow-selection]');
        const status = panel.querySelector('[data-flow-status]');
        const selectedEdges = panel.querySelector('[data-flow-selected-edges]');
        const movementSelect = panel.querySelector('[data-flow-move]');
        const rateTable = panel.querySelector('[data-flow-rates]');
        let availableMovements = [];
        function showRates() {
            const template = availableMovements[movementSelect.selectedIndex];
            rateTable.replaceChildren();
            if (!template) return;
            const details = template.content.cloneNode(true);
            for (const list of details.querySelectorAll('[data-move-visits]')) {
                list.replaceChildren(...visitDetails(list.dataset.moveVisits));
            }
            rateTable.append(details);
        }
        movementSelect.addEventListener('change', showRates);

        const visitHeading = panel.querySelector('[data-flow-visit-heading]');
        const selectedVisits = panel.querySelector('[data-flow-selected-visits]');
        const clearSelection = panel.querySelector('[data-flow-clear]');
        let selected = null;
        let frame = 0;

        function draw() {
            frame = 0;
            scrollHint.hidden = scroller.scrollWidth <= scroller.clientWidth + 1;
            if (!context) return;
            const bounds = surface.getBoundingClientRect();
            const ratio = Math.min(window.devicePixelRatio || 1, 2);
            canvas.width = Math.round(bounds.width * ratio);
            canvas.height = Math.round(bounds.height * ratio);
            context.setTransform(ratio, 0, 0, ratio, -bounds.left * ratio, -bounds.top * ratio);

            const horizontal = comparison.dataset.flowLayout === 'horizontal';
            const stroke = getComputedStyle(panel).getPropertyValue('--flow-stroke').trim();
            const nodeRects = new Map(Array.from(nodes.values(), node => [node, node.getBoundingClientRect()]));
            const labels = [];
            const point = (along, across) => horizontal ? [along, across] : [across, along];
            context.lineCap = 'round';
            for (const edge of edges) {
                const source = nodeRects.get(edge.from);
                const target = nodeRects.get(edge.to);
                const width = 1.2 + 5 * edge.sessions / maxSessions;
                const highlighted = selected && (edge.from === selected || edge.to === selected);

                context.strokeStyle = stroke;
                context.fillStyle = stroke;
                context.globalAlpha = selected ? (highlighted ? 1 : 0.16) : 0.62;
                context.lineWidth = width;
                context.setLineDash(['MORE', 'EXIT_CANDIDATES', 'OBSERVING'].includes(edge.to.dataset.flowKind) ? [4, 4] : []);

                // Draw in flow coordinates so the same curve and arrowhead work in either orientation.
                const origin = horizontal ? source.right : source.bottom;
                const destination = (horizontal ? target.left : target.top) - 3;
                const sourceCenter = horizontal ? source.top + source.height / 2 : source.left + source.width / 2;
                const targetCenter = horizontal ? target.top + target.height / 2 : target.left + target.width / 2;
                const middle = (origin + destination) / 2;
                const offset = 3 + width / 2;

                context.beginPath();
                context.moveTo(...point(origin, sourceCenter));
                context.bezierCurveTo(...point(middle, sourceCenter), ...point(middle, targetCenter), ...point(destination - 3, targetCenter));
                context.stroke();
                context.beginPath();
                context.moveTo(...point(destination, targetCenter));
                context.lineTo(...point(destination - 7, targetCenter - offset));
                context.lineTo(...point(destination - 7, targetCenter + offset));
                context.closePath();
                context.fill();
                if (highlighted) {
                    labels.push({position: point(middle, (sourceCenter + targetCenter) / 2), count: String(edge.sessions)});
                }
            }
            context.globalAlpha = 1;
            context.setLineDash([]);
            context.font = '700 10px system-ui';
            context.textAlign = 'center';
            context.textBaseline = 'middle';
            context.lineWidth = 1;
            for (const {position: [x, y], count} of labels) {
                const width = Math.max(18, Math.ceil(context.measureText(count).width) + 9);
                context.beginPath();
                if (context.roundRect) context.roundRect(x - width / 2, y - 7, width, 14, 5);
                else context.rect(x - width / 2, y - 7, width, 14);
                context.fillStyle = '#fff';
                context.fill();
                context.stroke();
                context.fillStyle = stroke;
                context.fillText(count, x, y);
            }
        }

        function scheduleDraw() {
            if (!frame) frame = requestAnimationFrame(draw);
        }

        function setSelection(node, scrollToDetail = false) {
            selected = node;
            const adjacent = edges.filter(edge => edge.from === selected || edge.to === selected);
            const connected = new Set(adjacent.map(edge => edge.from === selected ? edge.to : edge.from));
            selection.hidden = !selected;
            for (const button of nodes.values()) {
                button.setAttribute('aria-pressed', String(button === selected));
                button.toggleAttribute('data-flow-connected', connected.has(button));
            }
            if (selected) {
                status.textContent = selected.dataset.flowLabel + ' · 전체 도달 ' + selected.dataset.flowSessions +
                    '세션 · 그래프 표시 ' + selected.dataset.flowShown + '세션';
                selectedEdges.replaceChildren(...adjacent.map(edge => {
                    const item = document.createElement('li');
                    const movement = document.createElement('span');
                    const count = document.createElement('strong');
                    movement.textContent = edge.from === selected ? '다음 ' + edge.to.dataset.flowLabel : '이전 ' + edge.from.dataset.flowLabel;
                    count.textContent = edge.sessions + '세션';
                    item.append(movement, count);
                    return item;
                }));
                const id = selected.dataset.flowNode;
                availableMovements = movements.filter(move => move.dataset.origin === id)
                    .concat(movements.filter(move => move.dataset.destination === id));
                movementSelect.replaceChildren(...availableMovements.map(move =>
                    new Option((move.dataset.origin === id ? '다음 · ' : '이전 · ') + move.dataset.label)));
                showRates();
                const samples = visitDetails(selected.dataset.flowVisits);
                visitHeading.textContent = '이 노드를 거친 최근 세션 ' + samples.length + '개';
                selectedVisits.replaceChildren(...samples);
                if (samples.length === 1) selectedVisits.querySelector('details').open = true;
                if (scrollToDetail && visitHeading.getBoundingClientRect().bottom > window.innerHeight) {
                    status.scrollIntoView({block: 'nearest'});
                }
            }
            scheduleDraw();
        }

        for (const node of nodes.values()) {
            node.addEventListener('click', event => setSelection(selected === node ? null : node, event.detail > 0));
        }
        clearSelection.addEventListener('click', () => {
            const previous = selected;
            setSelection(null);
            previous?.focus();
        });

        new ResizeObserver(scheduleDraw).observe(surface);
        redraws.push(scheduleDraw);
        scheduleDraw();
    }
})();
