#!/usr/bin/env bash
#
# Copyright 2026 the FyrQL authors
#
# This Source Code Form is subject to the terms of the Mozilla Public
# License, v. 2.0. If a copy of the MPL was not distributed with this
# file, You can obtain one at https://mozilla.org/MPL/2.0/.
#
# This Source Code Form is "Incompatible With Secondary Licenses", as
# defined by the Mozilla Public License, v. 2.0.
#
# Builds the bundle of a release for the Central Portal of Maven Central, which is then
# uploaded by hand ("Publish Component"). Runs in Git Bash on Windows and in bash on Linux
# and macOS, from any directory; needs a JDK and, unless --no-sign, gpg with the key of the
# release.
#
#   .github/release/central-bundle.sh [--no-sign] [--no-build] [-- <further arguments of Maven>]
#
# It deploys all published modules with the profile release into target/central-staging,
# in the layout of a Maven repository with the signatures and checksums, checks that every
# module is there with its POM, JAR, sources and Javadoc, each with its signature and
# checksums, and packs the directory as target/central-bundle-<version>.zip. The JARs with
# everything are not published on Maven Central, whose limit on the size of the releases of a
# month they would exceed: the script puts them with their signatures and a list of their
# SHA-256 checksums into target/github-release-<version>, to attach to the release on GitHub.
# The tests do not run: run ./mvnw -B -ntp clean verify on the same commit first.
#
# --no-sign builds without signatures, to try the script; the Portal does not take such a
# bundle. GPG names the gpg to sign with, if it is not the one on the PATH, e.g. GPG=gpg2
# or GPG="/c/Program Files (x86)/GnuPG/bin/gpg.exe" for the gpg of Gpg4win in Git Bash.
# --no-build only checks and packs what target/central-staging holds.

set -euo pipefail

sign=true
build=true
maven_args=()
while [ $# -gt 0 ]; do
    case "$1" in
        --no-sign) sign=false ;;
        --no-build) build=false ;;
        --) shift; maven_args=("$@"); break ;;
        *) echo "usage: $0 [--no-sign] [--no-build] [-- <further arguments of Maven>]" >&2; exit 2 ;;
    esac
    shift
done

cd "$(dirname "$0")/../.."
gpg=${GPG:-gpg}

fail() {
    echo "central-bundle: $*" >&2
    exit 1
}

# The version of the build, from the root POM; a release has no -SNAPSHOT.
version=$(sed -n 's#^\t<version>\(.*\)</version>$#\1#p' pom.xml | head -n 1)
[ -n "$version" ] || fail "no version in pom.xml"
case "$version" in
    *-SNAPSHOT) fail "the version $version is a snapshot, not a release" ;;
esac
bom_version=$(sed -n 's#^\t<version>\(.*\)</version>$#\1#p' fyrql-bom/pom.xml | head -n 1)
[ "$bom_version" = "$version" ] || fail "the BOM has the version $bom_version, the build $version"

# The URL of the directory for Maven, which on Windows takes a path with a drive letter.
root=$(pwd -W 2>/dev/null || pwd)
case "$root" in
    /*) url="file://$root/target/central-staging" ;;
    *) url="file:///$root/target/central-staging" ;;
esac

signing=(-Dgpg.skip)
if $sign; then
    command -v "$gpg" > /dev/null || fail "no gpg: $gpg"
    executable=$(command -v "$gpg")
    if command -v cygpath > /dev/null; then
        executable=$(cygpath -w "$executable")
    fi
    signing=("-Dgpg.executable=$executable")
fi

echo "central-bundle: version $version, signed: $sign"
if $build; then
    # The clean of its own: the BOM, which has no parent, may come before the root project,
    # whose clean would delete what the BOM has deployed.
    ./mvnw -B -ntp -Prelease clean ${maven_args[@]+"${maven_args[@]}"}
    ./mvnw -B -ntp -Prelease deploy -DskipTests \
        "-DaltDeploymentRepository=central-staging::$url" "${signing[@]}" ${maven_args[@]+"${maven_args[@]}"}
fi

staging=target/central-staging
base=$staging/io/github/fyrql
[ -d "$base" ] || fail "nothing deployed to $base"

# The metadata of the repository is no part of a bundle, nor are the JARs of tests, which some
# modules attach for the tests of others.
find "$staging" \( -name 'maven-metadata.xml*' -o -name '*-tests.jar*' \) -delete

# The artifacts: the parent, the BOM and every module the BOM names.
expected=$( (echo fyrql; echo fyrql-bom;
             sed -n 's#^\t\t\t\t<artifactId>\(.*\)</artifactId>$#\1#p' fyrql-bom/pom.xml) | sort)
deployed=$(cd "$base" && ls -1 | sort)
if [ "$expected" != "$deployed" ]; then
    diff <(echo "$expected") <(echo "$deployed") >&2 || true
    fail "the deployed artifacts are not those of the BOM (< expected, > deployed)"
fi

problems=0
problem() {
    echo "central-bundle: $*" >&2
    problems=$((problems + 1))
}

# One file of an artifact with its checksums and, if signed, its signature.
check_file() {
    local file=$1
    [ -f "$file" ] || { problem "missing $file"; return; }
    [ -f "$file.md5" ] && [ "$(cat "$file.md5")" = "$(md5sum < "$file" | cut -d' ' -f1)" ] \
        || problem "no or a wrong MD5 checksum of $file"
    [ -f "$file.sha1" ] && [ "$(cat "$file.sha1")" = "$(sha1sum < "$file" | cut -d' ' -f1)" ] \
        || problem "no or a wrong SHA-1 checksum of $file"
    if $sign; then
        "$gpg" --batch --quiet --verify "$file.asc" "$file" 2> /dev/null \
            || problem "no or a wrong signature of $file"
    fi
}

for artifact in $deployed; do
    dir=$base/$artifact/$version
    [ -d "$dir" ] || { problem "no version $version of $artifact"; continue; }
    pom=$dir/$artifact-$version.pom
    [ -f "$pom" ] || { problem "missing $pom"; continue; }
    suffixes=(.pom)
    if ! grep -q '<packaging>pom</packaging>' "$pom"; then
        suffixes+=(.jar -sources.jar -javadoc.jar)
    fi
    allowed=()
    for suffix in "${suffixes[@]}"; do
        check_file "$dir/$artifact-$version$suffix"
        for extension in "" .md5 .sha1; do
            allowed+=("$artifact-$version$suffix$extension")
        done
        if $sign; then
            allowed+=("$artifact-$version$suffix.asc" "$artifact-$version$suffix.asc.md5"
                      "$artifact-$version$suffix.asc.sha1")
        fi
    done
    for file in "$dir"/*; do
        name=${file##*/}
        case " ${allowed[*]} " in
            *" $name "*) ;;
            *) problem "unexpected file $file" ;;
        esac
    done
done

# The JARs with everything, for the release on GitHub.
assets=target/github-release-$version
rm -rf "$assets"
mkdir -p "$assets"
for module in $(sed -n 's#^\t\t<module>\(.*-all\)</module>$#\1#p' pom.xml); do
    file=$module/target/$module-$version.jar
    [ -f "$file" ] || { problem "missing $file"; continue; }
    cp "$file" "$assets"
    if $sign; then
        "$gpg" --batch --quiet --verify "$file.asc" "$file" 2> /dev/null \
            || { problem "no or a wrong signature of $file"; continue; }
        cp "$file.asc" "$assets"
    fi
done
[ -n "$(ls "$assets")" ] || problem "no JARs with everything in pom.xml"

[ "$problems" -eq 0 ] || fail "no bundle, problems: $problems"

bundle=target/central-bundle-$version.zip
rm -f "$bundle"
jar=jar
if [ -n "${JAVA_HOME:-}" ]; then
    jar=$JAVA_HOME/bin/jar
fi
"$jar" --create --no-manifest --file "$bundle" -C "$staging" io
echo "central-bundle: $bundle with $(find "$staging" -type f | wc -l) files"
(cd "$assets" && sha256sum -- *.jar > SHA256SUMS)
echo "central-bundle: $assets for the release on GitHub:" $(cd "$assets" && ls)
