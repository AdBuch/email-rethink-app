Upstream: imap-proto 0.17.0 (crates.io), MIT OR Apache-2.0.
Local S2 patch: bound synchronous BODYSTRUCTURE and BodyExtension parser recursion
to 32 before parsing nested structures. Remove this patch once upstream has an
equivalent limit. The original source and licences are included.
