# Added by -PtntmuxR8Unused (scripts/android/run-r8-unused.sh). Without its optimizer, R8 lists in usage.txt only
# the code nothing in the app reaches, not code it inlines or merges, which scripts/ci/r8_unused.py checks.
-dontoptimize
