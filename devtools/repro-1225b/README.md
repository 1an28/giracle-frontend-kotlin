# 候補探し 2 回目 (2026-12-25) の再現テスト

main には入れない。`app/src/test/java/com/giracle/android/` に写し、
`./gradlew :app:testDebugUnitTest --rerun --tests '*Probe2Test' --tests '*Probe3Test'` で流す。
結果は合否でなく、`app/build/test-results/testDebugUnitTest/TEST-*Probe*.xml` の SHRINK・VIEW・NOTICE・CLOCK・QUOTE の行に出る。
縮めた画像は `app/build/probe/` に出る。確かめたのは b32be3d。
