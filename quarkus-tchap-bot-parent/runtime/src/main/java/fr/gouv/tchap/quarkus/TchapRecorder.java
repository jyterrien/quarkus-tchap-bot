package fr.gouv.tchap.quarkus;

import io.quarkus.runtime.annotations.Recorder;
import org.jboss.logging.Logger;

/**
 * Recorder pour transmettre au runtime des valeurs calculées au build time.
 * Pour l'instant, il ne fait que journaliser le démarrage de l'extension.
 * L'état du chiffrement, propriété du runtime, est journalisé par
 * TchapLifecycle.
 */
@Recorder
public class TchapRecorder {

	private static final Logger LOG = Logger.getLogger(TchapRecorder.class);

	public void logStartup() {
		LOG.info("Tchap Bot extension active");
	}
}
