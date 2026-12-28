# L-29 fixture: Wealthsimple-style synthetic demo export

`activities_demo.csv` is the owner's **synthetic** demo export (account `DEMO-NR-001`, 46 data rows, header on
line 1), supplied 2026-12-28 and copied here byte for byte. It is not a real broker export and says nothing about
what a real Wealthsimple file looks like (docs/owner-inputs.md B1/B2 stay open).

It holds no tax-logic expected values. Every figure the L-29 tests derive from it is plain arithmetic on the file's own
numbers (quantity x price, sums of buys and sells). Tax values are asserted only by relation to existing cited fixtures
(`tests/fixtures/cra/`, `tests/fixtures/l07/`); CAD amounts that need Bank of Canada rates are never written out.
