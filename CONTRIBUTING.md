# Contributing

Thank you for your interest in FyrQL.

## Issues

Issues are welcome: a bug with the version, the statement or code that shows it and what
happened instead, a question, or the wish for a feature or a source. A vulnerability goes
not into an issue but through private reporting, as [SECURITY.md](SECURITY.md) describes.

## Pull requests

Please open an issue first and agree there on what a pull request should change, before
you write it: a change that was not agreed on may not fit the plans for FyrQL, and would
then be work in vain. A pull request should

- be about one thing, with tests for what it changes;
- build and pass the tests with `./mvnw -B -ntp verify`, on Java 21 or later;
- keep to the style of the code around it;
- update the [manual](docs/manual.md), and the [README](README.md) or
  [getting started](docs/getting-started.md) where they describe what it changes.

[Building and testing](docs/manual.md#building-and-testing) describes the tests, the
databases they use and the profiles of the build.

## Releasing

A release is made by the maintainers, by hand:

1. Set the version in all POMs, the BOM and the examples included, and in the documents
   that name it, and run `./mvnw -B -ntp clean verify -Pexamples`.
2. Commit and push, without a tag yet, and wait until the build on GitHub has passed:
   publishing on Maven Central cannot be undone.
3. On that commit, build the bundle for Maven Central with
   `bash .github/release/central-bundle.sh`. It
   deploys the published modules, signed with gpg, into `target/central-staging`, checks
   that each has its POM, JAR, sources and Javadoc with signatures and checksums, and packs
   them as `target/central-bundle-<version>.zip`. The JARs with everything are not on
   Maven Central, whose limit on the size of the releases of a month they would exceed:
   the script puts them with their signatures and `SHA256SUMS` into
   `target/github-release-<version>`. `GPG` names another gpg than the one on the `PATH`,
   and `--no-sign` tries the script without signatures.
4. Try the JARs of `target/github-release-<version>`: the JDBC driver in DBeaver, a
   query through the Flight SQL server, and psql and DBeaver through the PostgreSQL wire
   protocol server.
5. Upload the bundle in the Central Portal ("Publish Component"), wait until it is
   validated, and publish it.
6. Tag the commit with the version and push the tag; the tag of a version from 1.0.0 on
   publishes the images of Docker. Images published for the first time are private:
   make them public in the settings of the packages of the organization.
7. Create the release on GitHub for the tag with its notes, and attach the files of
   `target/github-release-<version>`.

## License

FyrQL is licensed under the Mozilla Public License 2.0. By submitting a contribution, you
agree that it is licensed under the same license, and you confirm that you have the right
to submit it under it.
