# Discovery threshold audit, 2026-12-23

Machine-independent counts only: no time, no memory. Written on the development machine. Data: release v1.1.1 of the data sets.

| file | question | how to repeat |
|---|---|---|
| `<dataset>.csv`, `<dataset>.log` | does the integer discovery threshold change the work of any S1-S11 cell | `test.DiscoveryThresholdAudit` (arguments in `run_meta.json`) |
| `control/` | does the audit notice a threshold one unit higher | the same tool with its last argument 1 |
| `evaluate.py`, `evaluation.txt` | comparison of the two modes, and of the old mode with the measured campaign | `python3 evaluate.py <this directory> <checkout of campaign-9950x>` |
| `rounding_check.py`, `rounding_check.txt` | does the ceiling in double arithmetic ever exceed the exact one | `python3 rounding_check.py <data directory>` |
| `order_check.py`, `order_check.txt` | does the release keep the sequence order of the SPMF files | `python3 order_check.py <data library> <data directory>` |
| `seed-buffer-reading/` | does the other reading of the RIncHusp buffer change its answers | apply `AlgoRHUSP.patch`, compile `AltSeed.java.txt`, run with `-Dearly=true` and `false` |
| `SeedGrowth.java.txt` | how seeding grows when the old part shrinks at a fixed threshold and maximum period | probe source; its console output was not kept |

`control/` compares the old threshold with one two units higher (the integer form adds one, the defect adds another).
In `evaluation.txt` the rows named P-RIncHUSP-approx do not match by design: that variant seeds with a factor of 0.4 and has no discovery phase.
S4 B-Increasing on C8T1S5I8N5K is left out: it runs out of a 32 GB heap while seeding, so the campaign has no measurement of it either.
