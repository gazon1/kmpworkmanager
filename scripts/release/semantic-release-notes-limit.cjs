// The limit GitHub puts on the body of a release.
//
// https://docs.github.com/rest/releases/releases#create-a-release
const BODY_LIMIT = 125000;

// The body this plugin writes. It is below the limit of GitHub, and the room
// that is left is the room the marker takes: a body that is cut at the limit
// exactly has no place for the sentence that says the notes were cut.
const SAFE_LIMIT = 120000;

// What the cut body says in place of the notes it does not carry. The whole
// list of the commits of a release is in the compare link, and that link is
// the first line of the notes — so the link is never what the cut removes.
const MARKER =
  "\n\n_The list of the commits of this release is longer than the body GitHub accepts for a release; the whole list is in the compare link above._\n";

// The notes, cut at a line boundary so that the body never ends in half a
// line of markdown.
function truncate(notes, limit) {
  const cut = notes.slice(0, limit);
  const boundary = cut.lastIndexOf("\n");
  return `${cut.slice(0, boundary)}${MARKER}`;
}

// The plugin semantic-release calls between the notes and the publication.
//
// semantic-release reads every commit since the last release and writes them
// all into the body of the draft. A release that carries thousands of commits
// therefore writes a body that GitHub refuses: the publication fails with
// "body is too long", and a failure there leaves no draft — so the release
// that waits for the draft waits for nothing.
//
// The body is cut here, and only here. The notes themselves are not touched:
// the commits are still analysed, still counted, and still listed, and the
// cut is stated in the body so that a reader knows the list is shorter than
// the release.
module.exports = {
  // semantic-release calls every lifecycle hook as (pluginConfig, context). The template
  // this file was ported from had a single-argument signature, which meant the hook received
  // the plugin options instead of the semantic-release context. Accept the standard two-arg
  // call (and a direct single context argument) so the limit is actually applied.
  prepare(pluginConfig, context) {
    const resolvedContext = context === undefined ? pluginConfig : context;
    const release = resolvedContext && resolvedContext.nextRelease;
    if (!release || typeof release.notes !== "string") {
      return;
    }
    if (release.notes.length <= SAFE_LIMIT) {
      return;
    }
    release.notes = truncate(release.notes, SAFE_LIMIT);
    if (resolvedContext.logger) {
      resolvedContext.logger.warn(
        `The notes of ${release.gitTag} are longer than the body GitHub accepts (${BODY_LIMIT} characters); the body was cut and says so.`
      );
    }
  },
};

module.exports.BODY_LIMIT = BODY_LIMIT;
module.exports.SAFE_LIMIT = SAFE_LIMIT;
module.exports.truncate = truncate;
