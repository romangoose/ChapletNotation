# Any copyright is dedicated to the Public Domain.
# https://creativecommons.org/publicdomain/zero/1.0/

from dataclasses import dataclass
from typing import List, Optional, Set
from .ast import Range, Track
from .parser import Parser, split_top_level, normalize_for_sequence
from .semantics import (
    CounterState, evaluate_state, find_symbol, collect_beads,
)


@dataclass
class TrackEval:
    state: CounterState
    active_bead: Optional[str]          # find_symbol(track, T)


@dataclass
class EvalResult:
    ticks: int
    tracks: List[TrackEval]

    @property
    def active_beads(self) -> List[Optional[str]]:
        return [t.active_bead for t in self.tracks]


class NotationEngine:
    def __init__(self, full_formula: str):
        self.tracks: List[Track] = []
        for raw in split_top_level(full_formula, ';'):
            raw = raw.strip()
            if not raw:
                continue
            stages = [s.strip() for s in split_top_level(raw, '>') if s.strip()]
            if not stages:
                raise SyntaxError("Empty track")
            parsed = [Parser(st).parse() for st in stages]
            prefixes = [normalize_for_sequence(st) for st in parsed[:-1]]
            last = parsed[-1]
            body = last if (isinstance(last, Range) and last.count is None) \
                   else Range(None, None, last)
            self.tracks.append(Track(prefixes=prefixes, body=body))
        if not self.tracks:
            raise SyntaxError("No valid formula")

    def evaluate(self, ticks: int) -> EvalResult:
        if ticks < 0:
            ticks = 0
        track_evals = []
        for track in self.tracks:
            state = evaluate_state(track, ticks)
            bead = find_symbol(track, ticks) if ticks >= 1 else None
            track_evals.append(TrackEval(state, bead))
        return EvalResult(ticks, track_evals)

    def get_all_bead_names(self) -> Set[str]:
        s: Set[str] = set()
        for track in self.tracks:
            s |= collect_beads(track)
        return s
