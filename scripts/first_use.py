"""첫 사용 관찰자가 과제별 소요 시간과 도움 여부를 로컬에 기록합니다."""
import argparse
from collections import Counter
import json
import os
from pathlib import Path
import secrets
import statistics
import time


TASKS = {
    'demo': ('결제 예제 실행부터 Admin에서 구매 확인까지', None),
    'install': ('ZIP 전달부터 빈 DB 설치와 Admin 로그인까지', 900),
    'integrate': ('기능 등록부터 첫 구매의 노출 연결 확인까지', 600),
    'repeat': ('종료한 실험에서 설정을 바꿔 복제하고 새 실험 시작까지', 180),
    'baseline': ('운영값을 채택한 뒤 새 실험과 복제본의 대조군을 확인하고 현재 운영값을 기준으로 설정', None),
    'guardrail': ('등록만 한 가드레일과 감시 규칙이 켜진 이벤트를 구별하고 알림 설정 여부 확인', None),
    'decision': ('주 지표가 악화된 변형과 변화 폭을 확인하고 예외 채택 사유 검토', None),
    'rollback': ('운영값 채택부터 복구 후 새 평가로 이전 값 확인까지', None),
}


STEPS = {
    'install': ('준비 도구', '계정 설정', 'DB 시작', '서비스 시작', 'Admin 로그인'),
    'integrate': ('기능 등록', '실험 생성', '서비스 코드', '노출 수집', '전환 확인'),
    'repeat': ('원본 선택', '복제', '변형 변경', '시작 전 점검', '실험 시작'),
}


def observe(task):
    steps = STEPS.get(task, ())
    if steps:
        print('막힌 단계 번호를 h 또는 n 뒤에 입력할 수 있습니다. 예시 h 2')
        print(' · '.join(f'{index} {label}' for index, label in enumerate(steps, 1)))
    input(f'{TASKS[task][0]}\n시작할 때 Enter를 누르세요. ')
    start = time.monotonic()
    help_at = None
    blocker = None
    while True:
        try:
            action = input('도움 제공 h / 완료 확인 y / 중단 n  ').strip().lower()
        except (EOFError, KeyboardInterrupt):
            action = 'n'
        elapsed = round(time.monotonic() - start, 2)
        command, _, step = action.partition(' ')
        if step:
            if command not in ('h', 'n') or step not in {str(i) for i in range(1, len(steps) + 1)}:
                print('목록에 있는 단계 번호만 입력하세요.')
                continue
            if blocker is None:
                blocker = steps[int(step) - 1]
        if command == 'h' and help_at is None:
            help_at = elapsed
        if command in ('y', 'n'):
            return dict(task=task, completed=command == 'y', seconds=elapsed,
                        first_help_seconds=help_at, blocker=blocker)


def summarize(records):
    result = {}
    for task, (_, target) in TASKS.items():
        trials = [r for r in records if r['task'] == task]
        if not trials:
            continue
        done = [r for r in trials if r['completed']]
        solo = [r['seconds'] for r in done if r['first_help_seconds'] is None]
        blockers = Counter(r["blocker"] for r in trials if r.get("blocker"))
        result[task] = dict(target_seconds=target, blockers=dict(blockers), attempts=len(trials), stopped=len(trials) - len(done), assisted_completions=len(done) - len(solo),
                            independent_completions=len(solo), independent_percent=round(100 * len(solo) / len(trials), 1),
                            independent_median_seconds=statistics.median(solo) if solo else None,
                            independent_within_target=sum(s <= target for s in solo) if target else None)
    return result


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('task', choices=[*TASKS, 'summary'])
    parser.add_argument('directory', type=Path, help='관찰 기록 전용 폴더')
    args = parser.parse_args()
    if args.task == 'summary':
        if not args.directory.is_dir():
            parser.error('기록 폴더를 찾지 못했습니다.')
        files = args.directory.glob('trial-*.json')
        print(json.dumps(summarize([json.loads(f.read_text()) for f in files]), indent=2, ensure_ascii=False))
    else:
        args.directory.mkdir(mode=0o700, exist_ok=True)
        record = observe(args.task)
        path = args.directory / f'trial-{secrets.token_hex(12)}.json'
        with os.fdopen(os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), 'w') as output:
            print(json.dumps(record), file=output)
        print(path)
