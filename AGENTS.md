# Loop-- workspace

- Keep one Git worktree per branch under G:\Loop--. Keep the parent outside Git and retain main because it owns shared Git metadata. Run Git commands inside the relevant worktree.
- main is the GitHub default and stable branch. Never push, force-push or delete main. Only merge a same-repository develop PR after iOS source, iOS 16.3 and iOS 17.6 checks pass.
- Use develop for daily iOS development and testing. Target develop from temporary feat/<topic>, fix/<topic> and test/<topic> branches. Map slashes to hyphens in folder names.
- Keep loop-watch and loop-server independent. Push each only to its namesake remote branch. Never merge them into iOS branches.
- Preserve archive/pre-unify/* tags. Retire 16.3 only after both unified builds and all three packages (both unsigned IPAs and the 16.3 TrollStore IPA) have passed validation.
- Build both deployment targets from the same Loop commit and LoopWorkspace revision. Maintain dependency patches under Scripts/Patches. Do not inject application code during builds. Keep probes out of release builds.
- Check Info.plist, Mach-O targets, signed entitlements and archives. Test compatibility changes with simulated devices. Release v* tags from verified stable commits only.
- Use Chinese Conventional Commits. Before creating PRs, explain their number and scope and wait for confirmation. Target Enigma-Soul/Loop-- only.

## Codex attribution (CC)

End every Codex commit and PR description with the exact line below after a blank line. Verify it and preserve it when amending.

```text
Co-Authored-By: Codex <codex@openai.com>
```
