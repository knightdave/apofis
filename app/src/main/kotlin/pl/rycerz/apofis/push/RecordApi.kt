package pl.rycerz.apofis.push

import pl.rycerz.apofis.api.ApiError
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.api.SessionDto

/** The push registration records of one server, through one connection's client. */
interface RecordApi {
    /** Also returns when the record exists already: the id holds this install's random id. A retired id throws [ApiError.Conflict] `session_deleted`. */
    suspend fun create(id: String, title: String, prompt: String)

    /** Null when the record does not exist. */
    suspend fun read(id: String): SessionDto?
    suspend fun hide(id: String)
}

class HermesRecordApi(private val api: HermesApi) : RecordApi {
    override suspend fun create(id: String, title: String, prompt: String) {
        api.createSession(id, title, prompt)
    }

    override suspend fun read(id: String) = try {
        api.getSession(id)
    } catch (_: ApiError.NotFound) {
        null
    }

    // Pinning clears hidden on the server, so unpin in the same request.
    override suspend fun hide(id: String) {
        api.patchSession(id, pinned = false, hidden = true)
    }
}
