# CI performance

Changes must keep the full pull request CI run under 10 minutes of wall-clock time, measured from workflow creation until the required `check` job passes. Use the hosted run on the PR head to verify this before merging. If the run takes 10 minutes or longer, address the delay without skipping tests or weakening checks.
