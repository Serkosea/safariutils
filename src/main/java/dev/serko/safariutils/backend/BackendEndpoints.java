package dev.serko.safariutils.backend;

import java.net.URI;

/** Party transport and its token issuer move together when the new primary is ready. */
public final class BackendEndpoints {
	private static final String HOST = "api-dev.serkosea.dev";
	private static final String PARTY_HOST = "sm-safari-sync-primary.ethan-desnousse.workers.dev";
	public static final URI PARTY_SESSION = URI.create("https://" + PARTY_HOST + "/v1/auth/uuid/session");
	public static final URI UUID_SESSION = URI.create("https://" + HOST + "/v1/data/session");
	public static final URI PLAYERS = URI.create("https://" + HOST + "/v1/safari/players");
	public static final URI AUCTIONS = URI.create("https://" + HOST + "/v2/market/auctions");
	public static final URI SYNC = URI.create("wss://" + PARTY_HOST + "/v1/sync");
	private BackendEndpoints() { }
}
