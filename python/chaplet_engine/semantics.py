# Any copyright is dedicated to the Public Domain.
# https://creativecommons.org/publicdomain/zero/1.0/

from dataclasses import dataclass, field
from typing import List, Optional, Set, Tuple
from .ast import Node, Symbol, Range, Sequence, Track


def node_period(node: Node) -> Optional[int]:
    if isinstance(node, Symbol):
        return 1
    if isinstance(node, Sequence):
        total = 0
        for m in node.members:
            p = node_period(m)
            if p is None:
                return None
            total += p
        return total
    if isinstance(node, Range):
        if node.count is None:
            return None
        inner = node_period(node.body)
        return None if inner is None else node.count * inner
    if isinstance(node, Track):
        return None
    raise TypeError(f"Unknown node: {type(node)}")


@dataclass
class CounterState:
    node: Node
    counter: Optional[int]
    max_val: Optional[int]
    completing: bool
    status: str              # 'active' | 'completed' | 'not_started' | 'infinite'
    children: List['CounterState'] = field(default_factory=list)


def evaluate_state(node: Node, T: int) -> CounterState:
    if isinstance(node, Track):
        cum = 0
        active_pref_idx = None
        for i, p in enumerate(node_period(x) for x in node.prefixes):
            if T < cum + p:
                active_pref_idx = i
                break
            cum += p

        children: List[CounterState] = []
        if active_pref_idx is not None:
            for i, pref in enumerate(node.prefixes):
                if i < active_pref_idx:
                    children.append(_eval_at_max(pref))
                elif i == active_pref_idx:
                    children.append(evaluate_state(pref, T - cum))
                else:
                    children.append(_not_started_state(pref))
            children.append(_not_started_state(node.body))
        else:
            for pref in node.prefixes:
                children.append(_eval_at_max(pref))
            children.append(evaluate_state(node.body, T - cum))
        return CounterState(node, None, None, False, 'active', children)

    if isinstance(node, Symbol):
        return CounterState(node, None, None, False, 'active', [])

    if isinstance(node, Range):
        if node.count is None:
            inner_p = node_period(node.body)
            counter = T // inner_p
            inner = evaluate_state(node.body, T % inner_p)
            return CounterState(node, counter, None, False, 'infinite', [inner])
        inner_p = node_period(node.body)
        period = node.count * inner_p
        counter = (T // inner_p) % node.count
        completing = (T > 0 and T % period == 0)
        inner = evaluate_state(node.body, T % inner_p)
        return CounterState(node, counter, node.count, completing,
                            'active', [inner])

    if isinstance(node, Sequence):
        total = node_period(node)
        local = T % total
        members_p = [node_period(m) for m in node.members]
        cum, active_idx = 0, None
        for i, p in enumerate(members_p):
            if local < cum + p:
                active_idx = i
                break
            cum += p
        if active_idx is None:
            active_idx = len(node.members) - 1
            cum = total - members_p[active_idx]

        children = []
        for i, m in enumerate(node.members):
            if i < active_idx:
                children.append(_eval_at_max(m))
            elif i == active_idx:
                children.append(evaluate_state(m, local - cum))
            else:
                children.append(_not_started_state(m))
        return CounterState(node, None, None, False, 'active', children)

    raise TypeError(f"Unknown node: {type(node)}")


def _eval_at_max(node: Node) -> CounterState:
    if isinstance(node, Symbol):
        return CounterState(node, None, None, False, 'completed', [])
    if isinstance(node, Range):
        if node.count is None:
            raise ValueError("Cannot eval infinite range at max")
        inner = _eval_at_max(node.body)
        return CounterState(node, node.count, node.count, False, 'completed', [inner])
    if isinstance(node, Sequence):
        children = [_eval_at_max(m) for m in node.members]
        return CounterState(node, None, None, False, 'completed', children)
    raise TypeError(f"Unknown node: {type(node)}")


def _not_started_state(node: Node) -> CounterState:
    """Построить поддерево, целиком помеченное 'not_started' (каскадно)."""
    if isinstance(node, Symbol):
        return CounterState(node, None, None, False, 'not_started', [])
    if isinstance(node, Range):
        inner = _not_started_state(node.body)
        return CounterState(node, 0, node.count, False, 'not_started', [inner])
    if isinstance(node, Sequence):
        children = [_not_started_state(m) for m in node.members]
        return CounterState(node, None, None, False, 'not_started', children)
    raise TypeError(f"Unknown node: {type(node)}")


def find_active_leaf(state: CounterState) -> Optional[Symbol]:
    """Идёт по дереву вслед за status='active'; возвращает лист Symbol.

    Это «текущая позиция в дереве состояния» — та, что видна как активная
    ветка в CounterState после T тактов. Для T=0 это первый лист.
    """
    current = state
    while True:
        if isinstance(current.node, Symbol):
            return current.node
        # было: [c for c in current.children if c.status == 'active']
        active = [c for c in current.children if c.status in ('active', 'infinite')]
        if len(active) != 1:
            return None
        current = active[0]


def _get_active_path(node: Node, T: int) -> List[Tuple[Node, int, int]]:
    path: List[Tuple[Node, int, int]] = []
    def walk(n: Node, tick: int, depth: int):
        path.append((n, depth, tick))
        if isinstance(n, Symbol):
            return
        if isinstance(n, Range):
            ip = node_period(n.body)
            walk(n.body, tick % ip if ip else 0, depth + 1)
            return
        if isinstance(n, Sequence):
            total = node_period(n)
            local = tick % total
            cum = 0
            for m in n.members:
                mp = node_period(m)
                if local < cum + mp:
                    walk(m, local - cum, depth)
                    return
                cum += mp
            last = n.members[-1]
            walk(last, local - (total - node_period(last)), depth)
    walk(node, T, 0)
    return path


def _find_symbol_in_stage(stage: Node, stage_T: int) -> Optional[str]:
    path = _get_active_path(stage, stage_T - 1)
    base = None
    for n, _, _ in path:
        if isinstance(n, Symbol):
            base = n.name
    best_depth = None
    best_repl = None
    for n, depth, local_tick in path:
        if not isinstance(n, (Range, Sequence)) or not n.replacements:
            continue
        p = node_period(n)
        if p is None:
            continue
        if (local_tick + 1) == p:
            if best_depth is None or depth < best_depth:
                best_depth, best_repl = depth, n.replacements[-1]
    return best_repl if best_repl is not None else base


def find_symbol(node: Node, T: int) -> Optional[str]:
    """Бусина, обработанная на такте T (1-based). None при T<=0."""
    if T <= 0:
        return None
    if isinstance(node, Track):
        cum = 0
        for pref in node.prefixes:
            p = node_period(pref)
            if T <= cum + p:
                return _find_symbol_in_stage(pref, T - cum)
            cum += p
        return _find_symbol_in_stage(node.body, T - cum)
    return _find_symbol_in_stage(node, T)


def collect_beads(node: Node) -> Set[str]:
    if isinstance(node, Track):
        s: Set[str] = set()
        for pref in node.prefixes:
            s |= collect_beads(pref)
        s |= collect_beads(node.body)
        return s
    if isinstance(node, Symbol):
        return {node.name}
    if isinstance(node, Range):
        s = collect_beads(node.body); s.update(node.replacements); return s
    if isinstance(node, Sequence):
        s: Set[str] = set()
        for m in node.members:
            s |= collect_beads(m)
        s.update(node.replacements)
        return s
    return set()
