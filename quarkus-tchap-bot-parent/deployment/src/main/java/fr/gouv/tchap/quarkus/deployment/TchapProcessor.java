package fr.gouv.tchap.quarkus.deployment;

import static io.quarkus.deployment.annotations.ExecutionTime.STATIC_INIT;

import fr.gouv.tchap.quarkus.TchapRecorder;
import io.quarkus.deployment.annotations.BuildProducer;
import io.quarkus.deployment.annotations.BuildStep;
import io.quarkus.deployment.annotations.Record;
import io.quarkus.deployment.builditem.FeatureBuildItem;
import io.quarkus.deployment.builditem.nativeimage.ReflectiveClassBuildItem;
import io.quarkus.deployment.builditem.nativeimage.ServiceProviderBuildItem;

public class TchapProcessor {

	private static final String FEATURE = "tchap-bot";

	@BuildStep
	FeatureBuildItem feature() {
		return new FeatureBuildItem(FEATURE);
	}

	@BuildStep
	TchapFeatureBuildItem tchapFeature(TchapBuildTimeConfig buildTimeConfig) {
		// La référence à TchapConfig force Quarkus à l'enregistrer comme bean CDI.
		return new TchapFeatureBuildItem();
	}

	@BuildStep
	void registerForReflection(BuildProducer<ReflectiveClassBuildItem> reflective) {
		reflective.produce(ReflectiveClassBuildItem.builder("fr.gouv.tchap.matrix.core.sync.SyncEventParser",
				"fr.gouv.tchap.matrix.transport.http.VertxHttpTransport", "fr.gouv.tchap.quarkus.TchapClient",
				"fr.gouv.tchap.quarkus.events.TchapMessage", "fr.gouv.tchap.quarkus.events.TchapMessageEdited",
				"fr.gouv.tchap.quarkus.events.TchapReaction", "fr.gouv.tchap.quarkus.events.TchapMedia",
				"fr.gouv.tchap.quarkus.events.TchapEventPublisher").methods(true).fields(true).build());
	}

	@BuildStep
	void registerJacksonModules(BuildProducer<ServiceProviderBuildItem> services) {
		services.produce(ServiceProviderBuildItem.allProvidersFromClassPath("com.fasterxml.jackson.databind.Module"));
		// Implémentations du chiffrement : le client les cherche par ServiceLoader
		services.produce(
				ServiceProviderBuildItem.allProvidersFromClassPath("fr.gouv.tchap.matrix.crypto.CryptoService"));
	}

	@BuildStep
	@Record(STATIC_INIT)
	void logStartup(TchapRecorder recorder, TchapBuildTimeConfig config) {
		// Le chiffrement se configure au runtime : son état est journalisé au démarrage
		// par TchapLifecycle
		recorder.logStartup();
	}
}
