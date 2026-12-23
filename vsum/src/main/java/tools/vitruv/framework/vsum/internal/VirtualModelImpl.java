package tools.vitruv.framework.vsum.internal;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.resource.Resource;
import tools.vitruv.change.atomic.uuid.Uuid;
import tools.vitruv.change.atomic.uuid.UuidResolver;
import tools.vitruv.change.composite.description.PropagatedChange;
import tools.vitruv.change.composite.description.VitruviusChange;
import tools.vitruv.change.composite.propagation.ChangePropagationListener;
import tools.vitruv.change.correspondence.Correspondence;
import tools.vitruv.change.correspondence.view.CorrespondenceModelView;
import tools.vitruv.change.correspondence.view.EditableCorrespondenceModelView;
import tools.vitruv.change.interaction.InternalUserInteractor;
import tools.vitruv.change.interaction.UserInteractionBase;
import tools.vitruv.change.propagation.ChangePropagationMode;
import tools.vitruv.change.propagation.ChangePropagationObservableRegistry;
import tools.vitruv.change.propagation.ChangePropagationObserver;
import tools.vitruv.change.propagation.ChangePropagationSpecification;
import tools.vitruv.change.propagation.ChangePropagationStatus;
import tools.vitruv.change.propagation.ChangePropagationSpecificationProvider;
import tools.vitruv.change.propagation.PropagationReport;
import tools.vitruv.change.propagation.PropagationStepGuard;
import tools.vitruv.change.propagation.impl.ChangePropagator;
import tools.vitruv.framework.views.ViewSelector;
import tools.vitruv.framework.views.ViewType;
import tools.vitruv.framework.views.ViewTypeProvider;
import tools.vitruv.framework.views.ViewTypeRepository;
import tools.vitruv.framework.vsum.constraints.ConstraintCheckContext;
import tools.vitruv.framework.vsum.constraints.ConstraintDescriptor;
import tools.vitruv.framework.vsum.constraints.ConstraintValidationListener;
import tools.vitruv.framework.vsum.constraints.ConstraintValidationListener.Trigger;
import tools.vitruv.framework.vsum.constraints.ConstraintValidationReport;
import tools.vitruv.framework.vsum.helper.VsumFileSystemLayout;
import tools.vitruv.framework.vsum.internal.messages.ErrorMessages;
import tools.vitruv.framework.vsum.internal.messages.InfoMessages;
import tools.vitruv.framework.vsum.models.ModelReadAccess;
import tools.vitruv.framework.vsum.persistence.DefaultModelPersistence;
import tools.vitruv.framework.vsum.persistence.ModelPersistence;

/** The implementation of the {@link InternalVirtualModel} interface. */
public class VirtualModelImpl implements InternalVirtualModel, ChangePropagationObservableRegistry {
  private static final Logger LOGGER = LogManager.getLogger(VirtualModelImpl.class);

  private final ModelRepository resourceRepository;
  private final ViewTypeProvider viewTypeRepository;
  private final VsumFileSystemLayout fileSystemLayout;
  private final List<ChangePropagationListener> changePropagationListeners =
      new CopyOnWriteArrayList<>();
  private final List<ChangePropagationObserver> changePropagationObservers =
      new CopyOnWriteArrayList<>();

  private final ChangePropagationSpecificationProvider changePropagationSpecificationProvider;
  private final InternalUserInteractor userInteractor;
  private final ConstraintCheckerRegistry constraintCheckerRegistry;
  private final List<ConstraintValidationListener> constraintValidationListeners =
      new CopyOnWriteArrayList<>();
  private volatile boolean constraintValidationAfterPropagation;
  private volatile boolean autoSaveModels = true;

  /**
   * Guards {@link #propagationsRunning} and {@link #saveDeferred}, and is held while the models are
   * saved automatically, so that no propagation can start while they are saved.
   */
  private final Object propagationGate = new Object();

  /** The number of propagations of {@link #propagateChangeWithResult} that are running. */
  private int propagationsRunning;

  /** Whether an automatic save was deferred, because other propagations were running. */
  private boolean saveDeferred;
  private volatile ChangePropagationMode changePropagationMode =
      ChangePropagationMode.TRANSITIVE_CYCLIC;

  /**
   * Creates a new instance of the {@link VirtualModelImpl} class without constraint checkers.
   *
   * @param fileSystemLayout The file system layout of the virtual model.
   * @param userInteractor The user interactor.
   * @param viewTypeRepository The view type repository.
   * @param changePropagationSpecificationProvider The change propagation specification provider.
   */
  public VirtualModelImpl(
      VsumFileSystemLayout fileSystemLayout,
      InternalUserInteractor userInteractor,
      ViewTypeRepository viewTypeRepository,
      ChangePropagationSpecificationProvider changePropagationSpecificationProvider) {
    this(
        fileSystemLayout,
        userInteractor,
        viewTypeRepository,
        changePropagationSpecificationProvider,
        new ConstraintCheckerRegistry(List.of()));
  }

  /**
   * Creates a new instance of the {@link VirtualModelImpl} class.
   *
   * @param fileSystemLayout The file system layout of the virtual model.
   * @param userInteractor The user interactor.
   * @param viewTypeRepository The view type repository.
   * @param changePropagationSpecificationProvider The change propagation specification provider.
   * @param constraintCheckerRegistry The registry of the constraint checkers.
   */
  public VirtualModelImpl(
      VsumFileSystemLayout fileSystemLayout,
      InternalUserInteractor userInteractor,
      ViewTypeRepository viewTypeRepository,
      ChangePropagationSpecificationProvider changePropagationSpecificationProvider,
      ConstraintCheckerRegistry constraintCheckerRegistry) {
    this(
        fileSystemLayout,
        userInteractor,
        viewTypeRepository,
        changePropagationSpecificationProvider,
        constraintCheckerRegistry,
        DefaultModelPersistence.create());
  }

  /**
   * Creates a new instance of the {@link VirtualModelImpl} class.
   *
   * @param fileSystemLayout The file system layout of the virtual model.
   * @param userInteractor The user interactor.
   * @param viewTypeRepository The view type repository.
   * @param changePropagationSpecificationProvider The change propagation specification provider.
   * @param constraintCheckerRegistry The registry of the constraint checkers.
   * @param modelPersistence The strategy that loads and stores the models.
   */
  public VirtualModelImpl(
      VsumFileSystemLayout fileSystemLayout,
      InternalUserInteractor userInteractor,
      ViewTypeRepository viewTypeRepository,
      ChangePropagationSpecificationProvider changePropagationSpecificationProvider,
      ConstraintCheckerRegistry constraintCheckerRegistry,
      ModelPersistence modelPersistence) {
    this.fileSystemLayout = fileSystemLayout;
    this.viewTypeRepository = viewTypeRepository;
    resourceRepository =
        new ResourceRepositoryImpl(
            fileSystemLayout,
            checkNotNull(modelPersistence, ErrorMessages.MODEL_PERSISTENCE_NULL));

    this.changePropagationSpecificationProvider = changePropagationSpecificationProvider;
    this.userInteractor = userInteractor;
    this.constraintCheckerRegistry = checkNotNull(constraintCheckerRegistry);
  }

  /** Loads the existing models of the virtual model. */
  public void loadExistingModels() {
    resourceRepository.loadExistingModels();
  }

  /**
   * Exposes the change propagation specifications for further analysis.
   *
   * @return {@link Iterable} of {@link ChangePropagationSpecification}.
   */
  @Override
  public Iterable<ChangePropagationSpecification> getChangePropagationSpecifications() {
    return changePropagationSpecificationProvider;
  }

  @Override
  public synchronized EditableCorrespondenceModelView<Correspondence> getCorrespondenceModel() {
    return resourceRepository.getCorrespondenceModel();
  }

  @Override
  public synchronized ModelInstance getModelInstance(URI modelUri) {
    return resourceRepository.getModel(modelUri);
  }

  @Override
  public UuidResolver getUuidResolver() {
    return resourceRepository.getUuidResolver();
  }

  @Override
  public synchronized void save() {
    resourceRepository.saveOrDeleteModels();
  }

  @Override
  public synchronized List<PropagatedChange> propagateChange(VitruviusChange<Uuid> change) {
    checkNotNull(change, ErrorMessages.CHANGE_NULL);
    checkArgument(
        change.containsConcreteChange(),
        ErrorMessages.CHANGE_HAS_NO_CONCRETE_CHANGE,
        System.lineSeparator(),
        change);

    LOGGER.info(InfoMessages.START_PROPAGATION);
    startChangePropagation(change);

    ChangePropagator changePropagator =
        new ChangePropagator(
            resourceRepository,
            changePropagationSpecificationProvider,
            userInteractor,
            changePropagationMode);
    List<PropagatedChange> result =
        changePropagator.propagateChange(change, List.copyOf(changePropagationObservers));
    resourceRepository.propagationFinished(result);
    if (autoSaveModels) {
      save();
    }

    if (LOGGER.isTraceEnabled()) {
      LOGGER.trace(InfoMessages.TRACE_PROPAGATED_CHANGES, result);
    }

    finishChangePropagation(change, result);
    LOGGER.info(InfoMessages.FINISH_PROPAGATION);
    validateAutomatically(Trigger.PROPAGATION);
    return result;
  }

  @Override
  public PropagationReport propagateChangeWithResult(
      VitruviusChange<Uuid> change,
      PropagationStepGuard stepGuard,
      List<UserInteractionBase> answers,
      Consumer<List<PropagatedChange>> commit) {
    synchronized (propagationGate) {
      propagationsRunning++;
    }
    try {
      return propagateChangeWithResultRunning(change, stepGuard, answers, commit);
    } finally {
      synchronized (propagationGate) {
        propagationsRunning--;
        if (propagationsRunning == 0 && saveDeferred) {
          saveDeferred = false;
          save();
        }
      }
    }
  }

  /**
   * Saves the models at the end of a propagation, unless other propagations of {@link
   * #propagateChangeWithResult} are running: saving removes the correspondences of elements that
   * are not in a resource anymore, which may be elements another running propagation has removed
   * but not yet propagated, so the save is deferred until the last of the running propagations
   * finishes, which then saves. While the models are saved, no propagation can start.
   */
  private void saveOrDefer() {
    synchronized (propagationGate) {
      if (propagationsRunning > 1) {
        saveDeferred = true;
      } else {
        saveDeferred = false;
        save();
      }
    }
  }

  private PropagationReport propagateChangeWithResultRunning(
      VitruviusChange<Uuid> change,
      PropagationStepGuard stepGuard,
      List<UserInteractionBase> answers,
      Consumer<List<PropagatedChange>> commit) {
    checkNotNull(change, ErrorMessages.CHANGE_NULL);
    checkNotNull(stepGuard, "The step guard must not be null");
    checkNotNull(answers, "The answers must not be null");
    checkNotNull(commit, "The commit action must not be null");
    checkArgument(
        change.containsConcreteChange(),
        ErrorMessages.CHANGE_HAS_NO_CONCRETE_CHANGE,
        System.lineSeparator(),
        change);

    LOGGER.info(InfoMessages.START_PROPAGATION);
    startChangePropagation(change);

    ChangePropagator changePropagator =
        new ChangePropagator(
            resourceRepository,
            changePropagationSpecificationProvider,
            userInteractor,
            changePropagationMode);
    changePropagator.setStepGuard(stepGuard);
    // the models are saved first, as the commit action may read them from disk
    PropagationReport report =
        changePropagator.propagateChangeWithResult(
            change,
            List.copyOf(changePropagationObservers),
            answers,
            propagatedChanges -> {
              if (autoSaveModels) {
                saveOrDefer();
              }
              commit.accept(propagatedChanges);
            });

    if (report.status() == ChangePropagationStatus.SUCCEEDED) {
      if (LOGGER.isTraceEnabled()) {
        LOGGER.trace(InfoMessages.TRACE_PROPAGATED_CHANGES, report.propagatedChanges());
      }
      finishChangePropagation(change, report.propagatedChanges());
      LOGGER.info(InfoMessages.FINISH_PROPAGATION);
      validateAutomatically(Trigger.PROPAGATION);
    }
    return report;
  }

  private void startChangePropagation(VitruviusChange<Uuid> change) {
    if (LOGGER.isDebugEnabled()) {
      LOGGER.debug(InfoMessages.DEBUG_STARTED_SYNC, change);
    }
    changePropagationListeners.stream().forEach(it -> it.startedChangePropagation(change));
  }

  private void finishChangePropagation(
      VitruviusChange<Uuid> inputChange, Iterable<PropagatedChange> generatedChanges) {
    changePropagationListeners.stream()
        .forEach(it -> it.finishedChangePropagation(generatedChanges));
    if (LOGGER.isDebugEnabled()) {
      LOGGER.debug(InfoMessages.DEBUG_FINISHED_SYNC, inputChange);
    }
  }

  @Override
  public Path getFolder() {
    return fileSystemLayout.getVsumProjectFolder();
  }

  /**
   * Registers the given {@link ChangePropagationListener}. The listener must not be <code>null
   * </code>. Listeners can be registered at any time; a listener registered while a change is
   * propagated may be informed only about the end of that propagation.
   */
  @Override
  public void addChangePropagationListener(ChangePropagationListener propagationListener) {
    this.changePropagationListeners.add(
        checkNotNull(propagationListener, ErrorMessages.PROPAGATION_LISTENER_NULL));
  }

  /**
   * Unregisters the given {@link ChangePropagationListener}. The listener must not be <code>null
   * </code>.
   */
  @Override
  public void removeChangePropagationListener(ChangePropagationListener propagationListener) {
    this.changePropagationListeners.remove(
        checkNotNull(propagationListener, ErrorMessages.PROPAGATION_LISTENER_NULL));
  }

  @Override
  public void deregisterObserver(ChangePropagationObserver observer) {
    this.changePropagationObservers.remove(
        checkNotNull(observer, ErrorMessages.PROPAGATION_OBSERVER_NULL));
  }

  @Override
  public void registerObserver(ChangePropagationObserver observer) {
    this.changePropagationObservers.add(
        checkNotNull(observer, ErrorMessages.PROPAGATION_OBSERVER_NULL));
  }

  /**
   * Returns the name of the virtual model.
   *
   * @return The name of the virtual model
   */
  public String getName() {
    return getFolder().getFileName().toString();
  }

  @Override
  public void dispose() {
    try {
      resourceRepository.close();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
    VirtualModelRegistry.getInstance().deregisterVirtualModel(this);
  }

  @Override
  public Collection<Resource> getViewSourceModels() {
    return resourceRepository.getModelResources();
  }

  /**
   * {@inheritDoc}
   *
   * <p>Synchronized with change propagation.
   */
  @Override
  public synchronized <T> T executeExclusively(Supplier<T> action) {
    checkNotNull(action, "action");
    return action.get();
  }

  /**
   * {@inheritDoc}
   *
   * <p>Synchronized with change propagation, so the reader sees a consistent state.
   */
  @Override
  public synchronized <T> T readModels(Function<? super ModelReadAccess, ? extends T> reader) {
    checkNotNull(reader, "reader");
    try (VsumModelReadAccess access =
        new VsumModelReadAccess(
            resourceRepository.getModelResources(),
            getUuidResolver(),
            URI.createFileURI(getFolder().toAbsolutePath().toString()).appendSegment(""),
            getSpecificationMetamodels())) {
      return reader.apply(access);
    }
  }

  /**
   * Gets the root packages of the source and target metamodels of the change propagation
   * specifications that are registered in the global package registry.
   */
  private List<EPackage> getSpecificationMetamodels() {
    Set<String> nsUris = new LinkedHashSet<>();
    for (ChangePropagationSpecification specification : changePropagationSpecificationProvider) {
      nsUris.addAll(specification.getSourceMetamodelDescriptor().getNsUris());
      nsUris.addAll(specification.getTargetMetamodelDescriptor().getNsUris());
    }
    List<EPackage> metamodels = new ArrayList<>();
    for (String nsUri : nsUris) {
      EPackage metamodel = EPackage.Registry.INSTANCE.getEPackage(nsUri);
      if (metamodel != null && metamodel.getESuperPackage() == null) {
        metamodels.add(metamodel);
      }
    }
    return metamodels;
  }

  @Override
  public Collection<ViewType<?>> getViewTypes() {
    return viewTypeRepository.getViewTypes();
  }

  @Override
  public <S extends ViewSelector> S createSelector(ViewType<S> viewType) {
    /*
     * Note that ViewType.createSelector() accepts a ChangeableViewSource, which
     * VirtualModelImpl implements but not its publicly used interface VitualModel.
     * Thus calling viewType.createSelector(virtualModel) with virtualModel having
     * the static type VirtualModel is not possible, i.e., this method hides
     * implementation details and is not a convenience method.
     */
    return viewType.createSelector(this);
  }

  @Override
  public void setChangePropagationMode(ChangePropagationMode changePropagationMode) {
    this.changePropagationMode = changePropagationMode;
  }

  @Override
  public List<ConstraintDescriptor> getConstraints() {
    return constraintCheckerRegistry.getConstraints();
  }

  @Override
  public Optional<ConstraintDescriptor> getConstraint(String id) {
    return constraintCheckerRegistry.getConstraint(id);
  }

  /**
   * Restores the constraints changed while the virtual model was running before, and persists all
   * later changes in the storage folder. Called once while the virtual model is built.
   */
  public synchronized void loadConstraints() {
    constraintCheckerRegistry.restore(new ConstraintStore(fileSystemLayout.getConstraintsPath()));
  }

  @Override
  public synchronized ConstraintDescriptor createConstraint(String language, String source) {
    ConstraintDescriptor created = constraintCheckerRegistry.create(language, source);
    validateAutomatically(Trigger.CONSTRAINTS_CHANGED);
    return created;
  }

  @Override
  public synchronized ConstraintDescriptor updateConstraint(String id, String source) {
    ConstraintDescriptor updated = constraintCheckerRegistry.update(id, source);
    validateAutomatically(Trigger.CONSTRAINTS_CHANGED);
    return updated;
  }

  @Override
  public synchronized void deleteConstraint(String id) {
    constraintCheckerRegistry.delete(id);
    validateAutomatically(Trigger.CONSTRAINTS_CHANGED);
  }

  @Override
  public void setConstraintValidationAfterPropagation(boolean enabled) {
    constraintValidationAfterPropagation = enabled;
  }

  @Override
  public boolean isConstraintValidationAfterPropagation() {
    return constraintValidationAfterPropagation;
  }

  @Override
  public void setAutoSaveModels(boolean autoSaveModels) {
    this.autoSaveModels = autoSaveModels;
  }

  @Override
  public boolean doesAutoSaveModels() {
    return autoSaveModels;
  }

  @Override
  public void addConstraintValidationListener(ConstraintValidationListener listener) {
    constraintValidationListeners.add(checkNotNull(listener, "listener"));
  }

  @Override
  public void removeConstraintValidationListener(ConstraintValidationListener listener) {
    constraintValidationListeners.remove(listener);
  }

  /**
   * {@inheritDoc}
   *
   * <p>Notifies the {@link ConstraintValidationListener}s with {@link Trigger#REQUEST}.
   */
  @Override
  public synchronized ConstraintValidationReport validateConstraints() {
    ConstraintValidationReport report = validateAllConstraints();
    notifyConstraintValidationListeners(report, Trigger.REQUEST);
    return report;
  }

  /**
   * {@inheritDoc}
   *
   * <p>Synchronized with change propagation, so constraints are always checked on a consistent
   * state.
   */
  @Override
  public synchronized ConstraintValidationReport validateConstraints(
      Collection<String> constraintIds) {
    checkNotNull(constraintIds, "constraintIds");
    ConstraintCheckContext context =
        new ConstraintCheckContext() {
          @Override
          public Collection<Resource> getModelResources() {
            return Collections.unmodifiableCollection(resourceRepository.getModelResources());
          }

          @Override
          public CorrespondenceModelView<Correspondence> getCorrespondenceModel() {
            // getView creates a view that does not allow modifications
            return resourceRepository.getCorrespondenceModel().getView(Correspondence.class);
          }
        };
    return constraintCheckerRegistry.validate(context, getUuidResolver(), constraintIds);
  }

  private ConstraintValidationReport validateAllConstraints() {
    return validateConstraints(getConstraints().stream().map(ConstraintDescriptor::id).toList());
  }

  /**
   * Validates all constraints if enabled; must be called while this virtual model is locked. After
   * a propagation without constraints nothing is reported, whereas a change of the constraints is
   * always reported, so listeners also learn that the last constraint was deleted.
   */
  private void validateAutomatically(Trigger trigger) {
    if (!constraintValidationAfterPropagation
        || trigger == Trigger.PROPAGATION && getConstraints().isEmpty()) {
      return;
    }
    ConstraintValidationReport report;
    try {
      report = validateAllConstraints();
    } catch (RuntimeException e) {
      // a failing checker must not undo or fail the change that was already done
      LOGGER.error("Validating the constraints after a change failed", e);
      return;
    }
    notifyConstraintValidationListeners(report, trigger);
  }

  private void notifyConstraintValidationListeners(
      ConstraintValidationReport report, Trigger trigger) {
    for (ConstraintValidationListener listener : constraintValidationListeners) {
      try {
        listener.constraintsValidated(report, trigger);
      } catch (RuntimeException e) {
        LOGGER.error("A constraint validation listener failed", e);
      }
    }
  }
}
