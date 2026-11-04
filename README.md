# Gboard W to Ư


Tested on Gboard 18.1.3 & 18.1.4(`com.google.android.inputmethod.latin`).

The rules complete `ưo` as `ươ` when a tone or ending follows. Both
`bwosng` and `buwosng` produce `bướng`, as `buowsng` does.

Run `./gradlew :app:testDebugUnitTest` for the rule tests. To replay the stock
rules, set `GBOARD_VI_RULES` to a UTF-8 TSV with regex and replacement columns
extracted from the Gboard Vietnamese combination XML. The APK resource stays
outside the repository.

![](docs/wtelex.png)

## License

MIT
