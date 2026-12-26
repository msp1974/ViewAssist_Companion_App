# AI policy

You are welcome to use AI tools to contribute to VACA. The maintainer uses them too. What matters is that a person understands the change, has tested it and will answer questions about it.

## What we ask

- **Say so.** Tick the AI box in the pull request and name the tool. Being open about it won't count against you.
- **Read it all.** Go through every line before you submit. If you can't explain a line, take it out or ask about it in the PR.
- **Test it.** Run code changes on a real device or Home Assistant instance and say which. An AI tool telling you it works is not a test. If you couldn't test something, say that.
- **Keep it small.** One change per PR, without unrelated reformatting or refactoring. Open an issue before starting anything large.
- **Answer in your own words.** Please don't paste review comments into an AI tool and post its reply unread. Using AI to translate or tidy your English is fine.

The same applies to issues. Reports need to come from something you saw happen, and security reports need steps that reproduce the problem.

## What happens otherwise

A PR may be sent back or closed without a full review if it:

- shows no sign of having been read or tested by a person
- uses functions, settings or libraries that don't exist
- mixes in unrelated changes
- gets no reply to review questions within 14 days

You can reopen it, or open a new one, once that's sorted out. Repeated unreviewed submissions may lead to a block.

## Files that always get a close review

Changes to workflows, build files, dependencies, permissions, sign-in, the updater, the WebView bridge or AI instruction files are read line by line, whoever sends them. Please put these in their own PR where you can. Binary files need a link to their source so they can be rebuilt or downloaded independently.

## Automated agents

Please don't point an agent at this repository to open PRs, issues or comments without a person checking each one first.
