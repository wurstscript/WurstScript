# WurstScript

WurstScript compiles to Jass or Lua for Warcraft III maps.

[![Build](https://github.com/wurstscript/WurstScript/actions/workflows/build.yml/badge.svg)](https://github.com/wurstscript/WurstScript/actions/workflows/build.yml)
[![GitHub issues](https://img.shields.io/github/issues/wurstscript/WurstScript.svg)](https://github.com/wurstscript/WurstScript/issues)
[![GitHub pull requests](https://img.shields.io/github/issues-pr/wurstscript/WurstScript.svg)](https://github.com/wurstscript/WurstScript/pulls)
[![Coverage Status](https://coveralls.io/repos/github/wurstscript/WurstScript/badge.svg?branch=master)](https://coveralls.io/github/wurstscript/WurstScript?branch=master)

## Make a map

Follow the [setup guide](https://wurstscript.github.io/start.html) to install WurstScript and create a project.
The standard setup includes a Java runtime. See the [language manual](https://wurstscript.github.io/manual.html)
for examples or ask for help on [Discord](https://discord.gg/mSHZpWcadz).

## Report a bug

[Open an issue](https://github.com/wurstscript/WurstScript/issues/new/choose) with a small example,
the steps to reproduce the problem, and what you expected to happen. Include the compiler version
and whether you targeted Jass or Lua. The compiler and language server write logs to
`~/.wurst/logs`. Review the relevant entries for private information before sharing them.

## Work on the compiler

Read the [contribution guide](CONTRIBUTING.md) and open [de.peeeq.wurstscript](de.peeeq.wurstscript)
as a Gradle project in your IDE. Compiler development requires **JDK 27**.
The Gradle wrapper downloads the project's Gradle version on first use.

From `de.peeeq.wurstscript`, run a focused test while iterating on a change.

```sh
./gradlew test --tests tests.wurstscript.tests.ParserTests
```

On Windows, use `.\gradlew.bat` in place of `./gradlew`.

| Gradle task | Result |
| --- | --- |
| `test` | Run the full compiler test suite. |
| `shadowJar` | Build the compiler jar without installing it. |
| `make_for_userdir` | Replace your local compiler under `~/.wurst/wurst-compiler` and remove the legacy compiler jar. |
| `packageSlimCompilerDist` | Package the compiler, runtime and command-line launchers for the current platform. |

For a release, see the [release guide](docs/RELEASING.md), [version file](de.peeeq.wurstscript/version.txt)
and [release workflow](https://github.com/wurstscript/WurstScript/actions/workflows/release.yml).
Published packages are on [GitHub Releases](https://github.com/wurstscript/WurstScript/releases).

## Related projects

- [HelperScripts](HelperScripts/GAMEDATA.md) generates the compiler's game data and the standard library's ability wrappers.
- [wurst4vscode](https://github.com/wurstscript/wurst4vscode) provides the VS Code extension.
- [wurstscript.github.io](https://github.com/wurstscript/wurstscript.github.io) hosts the website and manual.
