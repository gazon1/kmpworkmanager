// Compile against the resolved Android public API and its Maven dependencies.
import dev.brewkits.kmpworkmanager.backend.BackendConfiguration;
import dev.brewkits.kmpworkmanager.backend.BackendOperations;
import dev.brewkits.kmpworkmanager.backend.BackendRuntime;
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest;
import dev.brewkits.kmpworkmanager.backend.KmpWorkManagerRuntime;
import dev.brewkits.kmpworkmanager.backend.PlatformBackend;
import dev.brewkits.kmpworkmanager.background.domain.Constraints;
import dev.brewkits.kmpworkmanager.background.domain.TaskCompletionEvent;
import dev.brewkits.kmpworkmanager.background.domain.TaskProgressEvent;
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger;
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory;
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult;
import dev.brewkits.kmpworkmanager.persistence.EventStore;
import kotlinx.coroutines.flow.SharedFlow;

final class AndroidFacadeConsumer {
    BackendOperations operations(KmpWorkManagerRuntime facade) {
        BackendRuntime core = facade;
        return core.getOperations();
    }

    BackendConfiguration configuration(PlatformBackend backend) {
        backend.getCapabilities();
        return new BackendConfiguration(5);
    }

    Constraints constraints(BackendTaskRequest request, WorkerFactory workers, EventStore store) {
        TaskTrigger trigger = request.getTrigger();
        return request.getConstraints();
    }

    SharedFlow<TaskCompletionEvent> completions(KmpWorkManagerRuntime facade) {
        return facade.getCompletionEvents();
    }

    SharedFlow<TaskProgressEvent> progress(KmpWorkManagerRuntime facade) {
        return facade.getProgressEvents();
    }

    WorkerResult result(WorkerResult result) {
        return result;
    }
}
