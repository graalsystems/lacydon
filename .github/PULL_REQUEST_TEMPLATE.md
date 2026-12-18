## Change
What this pull request changes, and why. French or English.

## Proof
The commands run and their results (`./mvnw -T1C verify`, `pnpm -C web -r test`, `./deploy/check-charts.sh`), screenshots for the console.

## The rules of CONTRIBUTING.md
- [ ] No secret in git
- [ ] The REST contract changes only by addition; a feature switched off answers 501 `feature_disabled`
- [ ] The charts create no Secret, Role, RoleBinding, NetworkPolicy, ResourceQuota or cluster-scoped object, and every pod meets the *restricted* Pod Security Standard
- [ ] Console: colours through the design tokens, texts through i18n (French and English)
- [ ] A test comes with the change
- [ ] Every commit carries `Signed-off-by` (`git commit -s`, the [DCO](DCO))
